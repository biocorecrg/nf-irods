package nextflow.irods.nio

import java.nio.file.attribute.BasicFileAttributeView
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
class IrodsFileAttributeView implements BasicFileAttributeView {
    private final org.irods.irods4j.low_level.api.IRODSApi$RcComm comm
    private final String path

    IrodsFileAttributeView(org.irods.irods4j.low_level.api.IRODSApi$RcComm comm, String path) {
        this.comm = comm
        this.path = path
    }

    @Override
    String name() {
        return "basic"
    }

    @Override
    BasicFileAttributes readAttributes() throws IOException {
        return new IrodsFileAttributes(comm, path)
    }

    @Override
    void setTimes(FileTime lastModifiedTime, FileTime lastAccessTime, FileTime createTime) throws IOException {
        // no-op
    }
}
