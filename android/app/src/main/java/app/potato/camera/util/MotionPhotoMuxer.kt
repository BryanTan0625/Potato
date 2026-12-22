package app.potato.camera.util

import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream

/**
 * Packages a film-rendered JPEG still and a film-filtered MP4 clip into a single
 * **Android Motion Photo V2** `.jpg` container (`GCamera:MotionPhoto="1"` + XMP `Container:Directory`
 * + appended MP4 bytes), natively playable in Samsung Gallery and Google Photos.
 */
object MotionPhotoMuxer {

    private val XMP_APP1_HEADER = "http://ns.adobe.com/xap/1.0/\u0000".toByteArray(Charsets.US_ASCII)

    /**
     * Builds the standard Android Motion Photo V2 XMP packet declaring the primary JPEG image
     * and the appended `video/mp4` motion item of exact length [videoLengthBytes].
     */
    fun buildMotionPhotoXmp(
        videoLengthBytes: Long,
        presentationTimestampUs: Long = 0L,
    ): String = buildString {
        append("<x:xmpmeta xmlns:x=\"adobe:ns:meta/\" x:xmptk=\"Potato Camera\">\n")
        append(" <rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\">\n")
        append("  <rdf:Description rdf:about=\"\"\n")
        append("    xmlns:GCamera=\"http://ns.google.com/photos/1.0/camera/\"\n")
        append("    xmlns:Container=\"http://ns.google.com/photos/1.0/container/\"\n")
        append("    xmlns:Item=\"http://ns.google.com/photos/1.0/container/item/\"\n")
        append("    GCamera:MotionPhoto=\"1\"\n")
        append("    GCamera:MotionPhotoVersion=\"1\"\n")
        append("    GCamera:MotionPhotoPresentationTimestampUs=\"$presentationTimestampUs\">\n")
        append("   <Container:Directory>\n")
        append("    <rdf:Seq>\n")
        append("     <rdf:li rdf:parseType=\"Resource\">\n")
        append("      <Container:Item\n")
        append("        Item:Mime=\"image/jpeg\"\n")
        append("        Item:Semantic=\"Primary\"\n")
        append("        Item:Length=\"0\"\n")
        append("        Item:Padding=\"0\"/>\n")
        append("     </rdf:li>\n")
        append("     <rdf:li rdf:parseType=\"Resource\">\n")
        append("      <Container:Item\n")
        append("        Item:Mime=\"video/mp4\"\n")
        append("        Item:Semantic=\"MotionPhoto\"\n")
        append("        Item:Length=\"$videoLengthBytes\"\n")
        append("        Item:Padding=\"0\"/>\n")
        append("     </rdf:li>\n")
        append("    </rdf:Seq>\n")
        append("   </Container:Directory>\n")
        append("  </rdf:Description>\n")
        append(" </rdf:RDF>\n")
        append("</x:xmpmeta>")
    }

    /**
     * Injects Motion Photo V2 XMP metadata into [stillJpeg] and appends [mp4File] directly after
     * the JPEG EOI (`FF D9`), writing the combined Motion Photo container to [outputFile].
     *
     * Safe to call on a JPEG that already has EXIF metadata (and strips any prior Motion Photo XMP
     * segment so EV re-edits stay clean and idempotent).
     */
    fun packMotionPhoto(
        stillJpeg: File,
        mp4File: File,
        outputFile: File,
        presentationTimestampUs: Long = 0L,
    ) {
        val jpegBytes = stillJpeg.readBytes()
        val mp4Length = mp4File.length()
        require(jpegBytes.size >= 4 && jpegBytes[0] == 0xFF.toByte() && jpegBytes[1] == 0xD8.toByte()) {
            "Invalid JPEG input: missing SOI marker"
        }
        require(mp4Length > 0L) { "MP4 motion clip is empty" }

        val xmpPayload = buildMotionPhotoXmp(mp4Length, presentationTimestampUs).toByteArray(Charsets.UTF_8)
        val app1Length = 2 + XMP_APP1_HEADER.size + xmpPayload.size
        require(app1Length <= 0xFFFF) { "XMP APP1 segment exceeds 64 KB limit ($app1Length bytes)" }

        val jpegEnd = findPrimaryJpegEnd(jpegBytes)

        outputFile.parentFile?.mkdirs()
        BufferedOutputStream(FileOutputStream(outputFile), 65_536).use { out ->
            // 1. Write JPEG SOI (FF D8)
            out.write(0xFF)
            out.write(0xD8)

            // 2. Walk header segments up to SOS (FF DA), keeping EXIF/JFIF/ICC/etc.
            //    and inserting our Motion Photo XMP APP1 right before the first non-APP0/APP1 segment.
            var pos = 2
            var xmpWritten = false

            fun writeXmpSegment() {
                if (xmpWritten) return
                out.write(0xFF)
                out.write(0xE1)
                out.write((app1Length shr 8) and 0xFF)
                out.write(app1Length and 0xFF)
                out.write(XMP_APP1_HEADER)
                out.write(xmpPayload)
                xmpWritten = true
            }

            while (pos + 1 < jpegEnd) {
                if (jpegBytes[pos] != 0xFF.toByte()) {
                    // Unexpected non-marker byte; flush remaining bytes cleanly
                    writeXmpSegment()
                    out.write(jpegBytes, pos, jpegEnd - pos)
                    pos = jpegEnd
                    break
                }
                // Skip fill 0xFF bytes
                var markerPos = pos + 1
                while (markerPos < jpegEnd && jpegBytes[markerPos] == 0xFF.toByte()) {
                    markerPos++
                }
                if (markerPos >= jpegEnd) break
                val marker = jpegBytes[markerPos].toInt() and 0xFF

                // Start of Scan (FF DA) or EOI (FF D9): emit XMP before scan and copy the rest verbatim
                if (marker == 0xDA || marker == 0xD9) {
                    writeXmpSegment()
                    out.write(jpegBytes, pos, jpegEnd - pos)
                    pos = jpegEnd
                    break
                }

                // Standalone markers (RST0..RST7, TEM) have no length field
                if (marker == 0x01 || marker in 0xD0..0xD7) {
                    out.write(jpegBytes, pos, markerPos + 1 - pos)
                    pos = markerPos + 1
                    continue
                }

                if (markerPos + 2 >= jpegEnd) {
                    writeXmpSegment()
                    out.write(jpegBytes, pos, jpegEnd - pos)
                    pos = jpegEnd
                    break
                }

                val segLen = ((jpegBytes[markerPos + 1].toInt() and 0xFF) shl 8) or
                    (jpegBytes[markerPos + 2].toInt() and 0xFF)
                val segEnd = (markerPos + 1 + segLen).coerceAtMost(jpegEnd)

                // Strip any stale Motion Photo XMP APP1 segment before writing our fresh one
                val isStaleMotionXmp = marker == 0xE1 && isMotionPhotoXmpSegment(jpegBytes, markerPos + 3, segEnd)
                if (!isStaleMotionXmp) {
                    // Insert our XMP right after APP0/APP1 (EXIF) segments
                    if (!xmpWritten && marker != 0xE0 && marker != 0xE1) {
                        writeXmpSegment()
                    }
                    out.write(jpegBytes, pos, segEnd - pos)
                }
                pos = segEnd
            }

            if (!xmpWritten) {
                writeXmpSegment()
            }

            // 3. Append raw MP4 bytes immediately after the JPEG EOI
            mp4File.inputStream().use { mp4In ->
                val buf = ByteArray(65_536)
                while (true) {
                    val read = mp4In.read(buf)
                    if (read <= 0) break
                    out.write(buf, 0, read)
                }
            }
            out.flush()
        }
    }

    /**
     * Extracts the byte offset where an appended MP4 begins (i.e. right after primary JPEG EOI),
     * or returns `jpegBytes.size` if no earlier EOI is found.
     */
    internal fun findPrimaryJpegEnd(jpegBytes: ByteArray): Int {
        var pos = 2
        val n = jpegBytes.size
        while (pos + 1 < n) {
            if (jpegBytes[pos] != 0xFF.toByte()) {
                pos++
                continue
            }
            var m = pos + 1
            while (m < n && jpegBytes[m] == 0xFF.toByte()) m++
            if (m >= n) return n
            val marker = jpegBytes[m].toInt() and 0xFF
            if (marker == 0xD9) return m + 1
            if (marker == 0x01 || marker in 0xD0..0xD7) {
                pos = m + 1
                continue
            }
            if (marker == 0xDA) {
                // Inside entropy-coded scan data: scan for unescaped FF D9 (skipping FF 00 and RST0..RST7)
                if (m + 2 >= n) return n
                val sosLen = ((jpegBytes[m + 1].toInt() and 0xFF) shl 8) or (jpegBytes[m + 2].toInt() and 0xFF)
                var scan = (m + 1 + sosLen).coerceAtMost(n)
                while (scan + 1 < n) {
                    if (jpegBytes[scan] == 0xFF.toByte()) {
                        val next = jpegBytes[scan + 1].toInt() and 0xFF
                        if (next == 0xD9) return scan + 2
                        if (next == 0x00 || next in 0xD0..0xD7) {
                            scan += 2
                            continue
                        }
                        if (next == 0xFF) {
                            scan++
                            continue
                        }
                    }
                    scan++
                }
                return n
            }
            if (m + 2 >= n) return n
            val segLen = ((jpegBytes[m + 1].toInt() and 0xFF) shl 8) or (jpegBytes[m + 2].toInt() and 0xFF)
            if (segLen < 2) return n
            pos = (m + 1 + segLen).coerceAtMost(n)
        }
        return n
    }

    private fun isMotionPhotoXmpSegment(bytes: ByteArray, payloadStart: Int, payloadEnd: Int): Boolean {
        val len = payloadEnd - payloadStart
        if (len <= XMP_APP1_HEADER.size) return false
        for (i in XMP_APP1_HEADER.indices) {
            if (bytes[payloadStart + i] != XMP_APP1_HEADER[i]) return false
        }
        val xml = String(
            bytes,
            payloadStart + XMP_APP1_HEADER.size,
            len - XMP_APP1_HEADER.size,
            Charsets.UTF_8,
        )
        return xml.contains("GCamera:MotionPhoto") || xml.contains("Container:Directory")
    }
}
