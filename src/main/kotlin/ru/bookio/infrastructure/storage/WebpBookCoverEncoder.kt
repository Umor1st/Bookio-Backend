package ru.bookio.infrastructure.storage

import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import javax.imageio.ImageIO
import javax.imageio.stream.MemoryCacheImageInputStream
import javax.imageio.stream.MemoryCacheImageOutputStream
import kotlin.math.roundToInt
import ru.bookio.application.books.BookCoverEncoder
import ru.bookio.application.books.CoverError
import ru.bookio.application.books.CoverErrorCode
import ru.bookio.application.books.MAX_COVER_PIXELS
import ru.bookio.application.books.MAX_COVER_SIDE

internal class WebpBookCoverEncoder : BookCoverEncoder {
    override fun encode(image: ByteArray): ByteArray {
        val decoded = decode(image)
        val scale = minOf(1.0, MAX_COVER_SIDE.toDouble() / maxOf(decoded.width, decoded.height))
        val resized = BufferedImage(
            (decoded.width * scale).roundToInt().coerceAtLeast(1),
            (decoded.height * scale).roundToInt().coerceAtLeast(1),
            if (decoded.colorModel.hasAlpha()) BufferedImage.TYPE_INT_ARGB else BufferedImage.TYPE_INT_RGB,
        )
        val graphics = resized.createGraphics()
        try {
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
            graphics.drawImage(decoded, 0, 0, resized.width, resized.height, null)
        } finally {
            graphics.dispose()
        }

        val bytes = ByteArrayOutputStream()
        val writer = ImageIO.getImageWritersByFormatName("webp").next()
        try {
            MemoryCacheImageOutputStream(bytes).use {
                writer.output = it
                writer.write(resized)
            }
        } finally {
            writer.dispose()
        }
        return bytes.toByteArray()
    }

    private fun decode(image: ByteArray): BufferedImage {
        if (image.isEmpty()) invalidImage()
        val format = when {
            image.startsWith(JPEG_SIGNATURE) -> "jpeg"
            image.startsWith(PNG_SIGNATURE) -> "png"
            image.startsWith(RIFF_SIGNATURE) && image.startsWith(WEBP_SIGNATURE, 8) -> "webp"
            else -> throw CoverError(CoverErrorCode.UNSUPPORTED_MEDIA_TYPE)
        }
        if (format == "png") verifyPngChunks(image)
        if (format == "webp" && ByteBuffer.wrap(image).order(ByteOrder.LITTLE_ENDIAN).getInt(4) != image.size - 8) {
            invalidImage()
        }

        val reader = ImageIO.getImageReadersByFormatName(format).next()
        try {
            MemoryCacheImageInputStream(ByteArrayInputStream(image)).use {
                reader.setInput(it, false, true)
                // При обрыве потока JPEG декодер может вернуть неполное изображение, выдав только предупреждение.
                reader.addIIOReadWarningListener { _, _ -> invalidImage() }
                val width = reader.getWidth(0)
                val height = reader.getHeight(0)
                if (width <= 0 || height <= 0 || width.toLong() * height > MAX_COVER_PIXELS) invalidImage()
                return reader.read(0)
            }
        } catch (failure: IOException) {
            invalidImage(failure)
        } catch (failure: RuntimeException) {
            // Плагины ImageIO могут сообщить о повреждённых данных через RuntimeException.
            if (failure is CoverError) throw failure
            invalidImage(failure)
        } finally {
            reader.dispose()
        }
    }

    private fun verifyPngChunks(image: ByteArray) {
        // ImageIO может принять PNG с неверной контрольной суммой или без завершающего блока IEND.
        val buffer = ByteBuffer.wrap(image)
        val crc = CRC32()
        var offset = PNG_SIGNATURE.size
        while (offset <= image.size - 12) {
            val length = buffer.getInt(offset)
            if (length !in 0..(image.size - offset - 12)) invalidImage()
            val typeOffset = offset + Int.SIZE_BYTES
            val crcOffset = typeOffset + Int.SIZE_BYTES + length
            crc.reset()
            crc.update(image, typeOffset, Int.SIZE_BYTES + length)
            if (crc.value.toInt() != buffer.getInt(crcOffset)) invalidImage()
            offset = crcOffset + Int.SIZE_BYTES
            if (buffer.getInt(typeOffset) == PNG_IEND) {
                if (length != 0 || offset != image.size) invalidImage()
                return
            }
        }
        invalidImage()
    }

    private fun ByteArray.startsWith(signature: ByteArray, offset: Int = 0): Boolean =
        size >= offset + signature.size && signature.indices.all { this[offset + it] == signature[it] }

    private fun invalidImage(cause: Throwable? = null): Nothing = throw CoverError(CoverErrorCode.INVALID_IMAGE, cause)

    private companion object {
        val JPEG_SIGNATURE = byteArrayOf(0xff.toByte(), 0xd8.toByte())
        val PNG_SIGNATURE = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)
        val RIFF_SIGNATURE = "RIFF".encodeToByteArray()
        val WEBP_SIGNATURE = "WEBP".encodeToByteArray()
        const val PNG_IEND = 0x49454e44
    }
}
