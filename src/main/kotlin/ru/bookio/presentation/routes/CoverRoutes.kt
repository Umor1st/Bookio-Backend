package ru.bookio.presentation.routes

import io.ktor.http.*
import io.ktor.http.content.PartData
import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.UnsupportedMediaTypeException
import io.ktor.server.request.*
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.*
import io.ktor.utils.io.readBuffer
import java.io.IOException
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.supervisorScope
import kotlinx.io.readByteArray
import ru.bookio.application.books.BookCoverService
import ru.bookio.application.books.CoverError
import ru.bookio.application.books.CoverErrorCode
import ru.bookio.application.books.MAX_COVER_BYTES
import ru.bookio.presentation.mapper.invalidBookRequest

internal const val PUBLIC_COVERS_PATH = "/media/covers"
private const val COVER_PART_LIMIT = MAX_COVER_BYTES + 1L

internal fun Route.publicCoverRoute(covers: BookCoverService) {
    get("$PUBLIC_COVERS_PATH/{key}") {
        val image = covers.read(call.parameters["key"].orEmpty())
        call.respondBytes(image, ContentType("image", "webp"))
    }
}

internal suspend fun ApplicationCall.receiveCover(): ByteArray {
    val type = try {
        request.contentType()
    } catch (_: BadContentTypeFormatException) {
        invalidBookRequest()
    }
    if (!type.match(ContentType.MultiPart.FormData)) throw UnsupportedMediaTypeException(type)

    // Ktor parses multipart in a child coroutine. Keep its failures local to request parsing.
    return supervisorScope {
        try {
            val multipart = receiveMultipart(formFieldLimit = COVER_PART_LIMIT)
            val part = multipart.readPart() ?: invalidBookRequest()
            val image = try {
                if (part !is PartData.FileItem || part.name != "file") invalidBookRequest()
                part.readCoverBytes()
            } catch (failure: Exception) {
                coroutineContext.cancelChildren()
                runCatching { part.release() }
                throw failure
            }
            part.release()
            multipart.readPart()?.let {
                coroutineContext.cancelChildren()
                runCatching { it.release() }
                invalidBookRequest()
            }
            image
        } catch (_: IOException) {
            invalidBookRequest()
        } catch (_: BadContentTypeFormatException) {
            invalidBookRequest()
        } finally {
            coroutineContext.cancelChildren()
        }
    }
}

private suspend fun PartData.FileItem.readCoverBytes(): ByteArray {
    if ((headers[HttpHeaders.ContentLength]?.toLongOrNull() ?: 0) > MAX_COVER_BYTES) {
        throw CoverError(CoverErrorCode.PAYLOAD_TOO_LARGE)
    }
    val channel = provider()
    val data = try {
        channel.readBuffer(COVER_PART_LIMIT).also {
            if (it.size <= MAX_COVER_BYTES) channel.closedCause?.let { cause -> throw cause }
        }
    } catch (failure: IOException) {
        // Ktor 3.6 can reject a chunk before making any of its bytes available to this reader.
        // Its multipart scanner reports the limit as an IOException with this message prefix.
        if (generateSequence<Throwable>(failure) { it.cause }.any {
                it.message?.startsWith("Limit of $COVER_PART_LIMIT bytes exceeded while searching for ") == true
            }
        ) throw CoverError(CoverErrorCode.PAYLOAD_TOO_LARGE)
        throw failure
    }
    if (data.size > MAX_COVER_BYTES) throw CoverError(CoverErrorCode.PAYLOAD_TOO_LARGE)
    return data.readByteArray()
}
