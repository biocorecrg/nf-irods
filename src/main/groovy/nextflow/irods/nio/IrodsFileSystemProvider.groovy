package nextflow.irods.nio

import java.nio.channels.SeekableByteChannel
import java.nio.file.*
import java.nio.file.attribute.*
import java.nio.file.spi.FileSystemProvider
import java.nio.channels.FileChannel
import java.util.concurrent.ExecutorService
import org.slf4j.Logger
import org.slf4j.LoggerFactory

class IrodsFileSystemProvider extends FileSystemProvider {
    private static final Logger log = LoggerFactory.getLogger(IrodsFileSystemProvider)
    private static Map sessionConfig = [:]
    
    static void setSessionConfig(Map config) {
        this.sessionConfig = config
    }

    static Map getSessionConfig() {
        def config = [:]
        if (sessionConfig) {
            config.putAll(sessionConfig)
        }
        try {
            def session = nextflow.Global.session
            if (session?.config?.irods instanceof Map) {
                config.putAll((Map) session.config.irods)
            }
        } catch (Throwable e) {
            log.trace("Could not read irods config from Global session", e)
        }
        return config
    }

    private final Map<URI, IrodsFileSystem> fileSystems = [:]

    @Override
    String getScheme() {
        return "irods"
    }

    @Override
    FileSystem newFileSystem(URI uri, Map<String, ?> env) throws IOException {
        synchronized (fileSystems) {
            if (fileSystems.containsKey(uri)) {
                throw new FileSystemAlreadyExistsException()
            }
            def fs = new IrodsFileSystem(this, uri, getSessionConfig())
            fileSystems.put(uri, fs)
            return fs
        }
    }

    @Override
    FileSystem getFileSystem(URI uri) {
        synchronized (fileSystems) {
            def fs = fileSystems.get(uri)
            if (!fs) {
                fs = new IrodsFileSystem(this, uri, getSessionConfig())
                fileSystems.put(uri, fs)
            }
            return fs
        }
    }

    @Override
    Path getPath(URI uri) {
        return getFileSystem(uri).getPath(uri.getPath())
    }

    @Override
    InputStream newInputStream(Path path, OpenOption... options) throws IOException {
        log.info("Staging file from iRODS into Nextflow workspace: ${path}")
        try {
            def fs = (IrodsFileSystem) path.getFileSystem()
            return new BufferedInputStream(new org.irods.irods4j.high_level.io.IRODSDataObjectInputStream(fs.getRcComm(), path.toString()))
        } catch (Exception e) {
            throw new IOException("Failed to open input stream for " + path + ": " + e.getMessage(), e)
        }
    }

    @Override
    OutputStream newOutputStream(Path path, OpenOption... options) throws IOException {
        log.info("Writing file to iRODS: ${path}")
        try {
            def fs = (IrodsFileSystem) path.getFileSystem()
            def comm = fs.getRcComm()
            def parent = org.irods.irods4j.high_level.vfs.LogicalPath.parentPath(path.toString())
            if (parent && !org.irods.irods4j.high_level.vfs.IRODSFilesystem.exists(comm, parent)) {
                org.irods.irods4j.high_level.vfs.IRODSFilesystem.createCollections(comm, parent)
            }
            return new BufferedOutputStream(new org.irods.irods4j.high_level.io.IRODSDataObjectOutputStream(comm, path.toString(), true, true))
        } catch (Exception e) {
            throw new IOException("Failed to open output stream for " + path + ": " + e.getMessage(), e)
        }
    }

    @Override
    SeekableByteChannel newByteChannel(Path path, Set<? extends OpenOption> options, FileAttribute<?>... attrs) throws IOException {
        // Fallback SeekableByteChannel using local temporary files
        Path tempFile = Files.createTempFile("irods-channel-", ".tmp")
        boolean isWrite = options.contains(StandardOpenOption.WRITE) || options.contains(StandardOpenOption.APPEND)
        boolean isRead = options.contains(StandardOpenOption.READ) || !isWrite

        def fs = (IrodsFileSystem) path.getFileSystem()
        boolean fileExists = false
        try {
            fileExists = org.irods.irods4j.high_level.vfs.IRODSFilesystem.exists(fs.getRcComm(), path.toString())
        } catch (Exception e) {
            log.warn("Failed to check file existence for " + path, e)
        }

        if (isRead && fileExists) {
            newInputStream(path).withStream { input ->
                Files.newOutputStream(tempFile).withStream { out ->
                    input.transferTo(out)
                }
            }
        }

        FileChannel localChannel = FileChannel.open(tempFile, options)
        return new SeekableByteChannel() {
            @Override
            int read(java.nio.ByteBuffer dst) throws IOException {
                return localChannel.read(dst)
            }

            @Override
            int write(java.nio.ByteBuffer src) throws IOException {
                return localChannel.write(src)
            }

            @Override
            long position() throws IOException {
                return localChannel.position()
            }

            @Override
            SeekableByteChannel position(long newPosition) throws IOException {
                localChannel.position(newPosition)
                return this
            }

            @Override
            long size() throws IOException {
                return localChannel.size()
            }

            @Override
            SeekableByteChannel truncate(long size) throws IOException {
                localChannel.truncate(size)
                return this
            }

            @Override
            boolean isOpen() {
                return localChannel.isOpen()
            }

            @Override
            void close() throws IOException {
                try {
                    localChannel.close()
                    if (isWrite) {
                        // Upload back to iRODS
                        newOutputStream(path).withStream { out ->
                            Files.newInputStream(tempFile).withStream { input ->
                                input.transferTo(out)
                            }
                        }
                    }
                } finally {
                    Files.deleteIfExists(tempFile)
                }
            }
        }
    }

    @Override
    DirectoryStream<Path> newDirectoryStream(Path dir, DirectoryStream.Filter<? super Path> filter) throws IOException {
        log.debug("TRACE: Entering newDirectoryStream for path: ${dir}")
        try {
            def fs = (IrodsFileSystem) dir.getFileSystem()
            def comm = fs.getRcComm()
            def status = org.irods.irods4j.high_level.vfs.IRODSFilesystem.status(comm, dir.toString())
            if (!org.irods.irods4j.high_level.vfs.IRODSFilesystem.exists(status)) {
                throw new NoSuchFileException(dir.toString())
            }
            if (!org.irods.irods4j.high_level.vfs.IRODSFilesystem.isCollection(status)) {
                throw new NotDirectoryException(dir.toString())
            }
            log.debug("TRACE: Calling IRODSCollectionIterator for ${dir}")
            def it = new org.irods.irods4j.high_level.vfs.IRODSCollectionIterator(comm, dir.toString())
            List<Path> paths = []
            for (def entry : it) {
                def name = org.irods.irods4j.high_level.vfs.LogicalPath.objectName(entry.path())
                paths.add(dir.resolve(name))
            }
            log.debug("Filtered paths: ${paths}")
            List<Path> filteredPaths = paths.findAll { Path p -> filter == null || filter.accept(p) }
            
            return new DirectoryStream<Path>() {
                @Override
                Iterator<Path> iterator() {
                    return filteredPaths.iterator()
                }
                @Override
                void close() throws IOException {}
            }
        } catch (Exception e) {
            log.error("Failed to list directory " + dir + ": " + e.getMessage(), e)
            throw new IOException("Failed to list directory " + dir + ": " + e.getMessage(), e)
        }
    }

    @Override
    void createDirectory(Path dir, FileAttribute<?>... attrs) throws IOException {
        try {
            def fs = (IrodsFileSystem) dir.getFileSystem()
            def comm = fs.getRcComm()
            if (org.irods.irods4j.high_level.vfs.IRODSFilesystem.exists(comm, dir.toString())) {
                throw new FileAlreadyExistsException(dir.toString())
            }
            if (!org.irods.irods4j.high_level.vfs.IRODSFilesystem.createCollection(comm, dir.toString())) {
                throw new IOException("Failed to create directory: " + dir)
            }
        } catch (Exception e) {
            if (e instanceof FileAlreadyExistsException) throw e
            throw new IOException("Failed to create directory: " + dir, e)
        }
    }

    @Override
    void delete(Path path) throws IOException {
        try {
            def fs = (IrodsFileSystem) path.getFileSystem()
            def comm = fs.getRcComm()
            if (!org.irods.irods4j.high_level.vfs.IRODSFilesystem.exists(comm, path.toString())) {
                throw new NoSuchFileException(path.toString())
            }
            if (!org.irods.irods4j.high_level.vfs.IRODSFilesystem.remove(comm, path.toString())) {
                throw new IOException("Failed to delete " + path)
            }
        } catch (Exception e) {
            if (e instanceof NoSuchFileException) throw e
            throw new IOException("Failed to delete " + path, e)
        }
    }

    @Override
    void copy(Path source, Path target, CopyOption... options) throws IOException {
        log.info("Staging file from ${source} into ${target}")
        try {
            def fs = (IrodsFileSystem) source.getFileSystem()
            def comm = fs.getRcComm()
            org.irods.irods4j.high_level.vfs.IRODSFilesystem.copy(comm, source.toString(), target.toString())
        } catch (Exception e) {
            throw new IOException("Failed to copy from " + source + " to " + target + ": " + e.getMessage(), e)
        }
    }

    @Override
    void move(Path source, Path target, CopyOption... options) throws IOException {
        log.info("Moving file from ${source} to ${target}")
        try {
            def fs = (IrodsFileSystem) source.getFileSystem()
            def comm = fs.getRcComm()
            def parent = org.irods.irods4j.high_level.vfs.LogicalPath.parentPath(target.toString())
            if (parent && !org.irods.irods4j.high_level.vfs.IRODSFilesystem.exists(comm, parent)) {
                org.irods.irods4j.high_level.vfs.IRODSFilesystem.createCollections(comm, parent)
            }
            org.irods.irods4j.high_level.vfs.IRODSFilesystem.rename(comm, source.toString(), target.toString())
        } catch (Exception e) {
            throw new IOException("Failed to move " + source + " to " + target + ": " + e.getMessage(), e)
        }
    }

    @Override
    boolean isSameFile(Path path, Path path2) throws IOException {
        return path.toAbsolutePath().toString() == path2.toAbsolutePath().toString()
    }

    @Override
    boolean isHidden(Path path) throws IOException {
        return path.getFileName()?.toString()?.startsWith(".") ?: false
    }

    @Override
    FileStore getFileStore(Path path) throws IOException {
        return null
    }

    @Override
    void checkAccess(Path path, AccessMode... modes) throws IOException {
        try {
            def fs = (IrodsFileSystem) path.getFileSystem()
            def comm = fs.getRcComm()
            if (!org.irods.irods4j.high_level.vfs.IRODSFilesystem.exists(comm, path.toString())) {
                throw new NoSuchFileException(path.toString())
            }
        } catch (Exception e) {
            if (e instanceof NoSuchFileException) throw e
            throw new IOException("Failed to check access for " + path + ": " + e.getMessage(), e)
        }
    }

    @Override
    <V extends FileAttributeView> V getFileAttributeView(Path path, Class<V> type, LinkOption... options) {
        if (type == BasicFileAttributeView.class) {
            def fs = (IrodsFileSystem) path.getFileSystem()
            return (V) new IrodsFileAttributeView(fs.getRcComm(), path.toString())
        }
        return null
    }

    @Override
    <A extends BasicFileAttributes> A readAttributes(Path path, Class<A> type, LinkOption... options) throws IOException {
        if (type == BasicFileAttributes.class) {
            def fs = (IrodsFileSystem) path.getFileSystem()
            return (A) new IrodsFileAttributes(fs.getRcComm(), path.toString())
        }
        throw new UnsupportedOperationException("Unsupported attribute type: " + type)
    }

    @Override
    Map<String, Object> readAttributes(Path path, String attributes, LinkOption... options) throws IOException {
        // Basic implementation for reading attributes as map
        def attrs = readAttributes(path, BasicFileAttributes.class, options)
        return [
            "lastModifiedTime": attrs.lastModifiedTime(),
            "lastAccessTime": attrs.lastAccessTime(),
            "creationTime": attrs.creationTime(),
            "isRegularFile": attrs.isRegularFile(),
            "isDirectory": attrs.isDirectory(),
            "isSymbolicLink": attrs.isSymbolicLink(),
            "isOther": attrs.isOther(),
            "size": attrs.size()
        ]
    }

    @Override
    void setAttribute(Path path, String attribute, Object value, LinkOption... options) throws IOException {
        throw new UnsupportedOperationException("Setting attributes not supported")
    }
}
