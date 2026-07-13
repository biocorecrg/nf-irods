package nextflow.irods.nio

import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.io.IOException

class IrodsFileAttributes implements BasicFileAttributes {
    private final boolean isDir
    private final boolean isFile
    private final long length
    private final long lastModified

    IrodsFileAttributes(org.irods.irods4j.low_level.api.IRODSApi$RcComm comm, String path) {
        try {
            def status = org.irods.irods4j.high_level.vfs.IRODSFilesystem.status(comm, path)
            if (!org.irods.irods4j.high_level.vfs.IRODSFilesystem.exists(status)) {
                throw new java.nio.file.NoSuchFileException(path)
            }
            this.isDir = org.irods.irods4j.high_level.vfs.IRODSFilesystem.isCollection(status)
            this.isFile = org.irods.irods4j.high_level.vfs.IRODSFilesystem.isDataObject(status)
            this.length = this.isFile ? org.irods.irods4j.high_level.vfs.IRODSFilesystem.dataObjectSize(comm, path) : 0L
            this.lastModified = org.irods.irods4j.high_level.vfs.IRODSFilesystem.lastWriteTime(comm, path) * 1000L
        } catch (Exception e) {
            if (e instanceof java.nio.file.NoSuchFileException) {
                throw e
            }
            throw new IOException("Failed to read attributes for " + path, e)
        }
    }

    @Override
    FileTime lastModifiedTime() {
        return FileTime.fromMillis(lastModified)
    }

    @Override
    FileTime lastAccessTime() {
        return FileTime.fromMillis(lastModified)
    }

    @Override
    FileTime creationTime() {
        return FileTime.fromMillis(lastModified)
    }

    @Override
    boolean isRegularFile() {
        return isFile
    }

    @Override
    boolean isDirectory() {
        return isDir
    }

    @Override
    boolean isSymbolicLink() {
        return false
    }

    @Override
    boolean isOther() {
        return false
    }

    @Override
    long size() {
        return length
    }

    @Override
    Object fileKey() {
        return null
    }
}
