package no.grblcommander.filesystem.grbl

import java.io.IOException

class GrblStorageException internal constructor(
    val kind: Kind,
    message: String,
    val errorCode: Int? = null,
    cause: Throwable? = null,
) : IOException(message, cause) {
    enum class Kind {
        UNSUPPORTED,
        NOT_MOUNTED,
        MEDIA_ERROR,
        DIRECTORY_UNAVAILABLE,
        ACCESS_DENIED,
        REJECTED,
        MALFORMED_RESPONSE,
        INVALID_PATH,
        RESTORE_FAILED,
        FILE_EXISTS,
        FILE_NOT_FOUND,
        TRANSFER_FAILED,
        WRITE_UNCONFIRMED,
    }
}
