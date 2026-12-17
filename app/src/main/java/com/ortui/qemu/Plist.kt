// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.qemu

import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Minimal Apple property-list reader: XML plists and binary plists
 * ("bplist00"). Dicts become Map<String, Any?>, arrays List<Any?>, integers
 * Long, data ByteArray. Enough for IPSW metadata (BuildManifest.plist).
 */
object Plist {

    fun parse(bytes: ByteArray): Any? =
        if (bytes.size >= 8 && String(bytes, 0, 8, Charsets.US_ASCII) == "bplist00") {
            parseBinary(bytes)
        } else {
            parseXml(bytes)
        }

    private fun parseXml(bytes: ByteArray): Any? {
        val factory = DocumentBuilderFactory.newInstance()
        factory.isNamespaceAware = false
        val document = factory.newDocumentBuilder().parse(ByteArrayInputStream(bytes))
        val root = document.documentElement
        val first = (0 until root.childNodes.length)
            .map { root.childNodes.item(it) }
            .filterIsInstance<Element>()
            .firstOrNull()
        return valueOf(first)
    }

    private fun valueOf(element: Element?): Any? = when (element?.tagName) {
        null -> null
        "dict" -> {
            val map = LinkedHashMap<String, Any?>()
            var key: String? = null
            var child = element.firstChild
            while (child != null) {
                if (child is Element) {
                    if (child.tagName == "key") {
                        key = child.textContent
                    } else {
                        map[key.orEmpty()] = valueOf(child)
                        key = null
                    }
                }
                child = child.nextSibling
            }
            map
        }
        "array" -> (0 until element.childNodes.length)
            .map { element.childNodes.item(it) }
            .filterIsInstance<Element>()
            .map { valueOf(it) }
        "string", "date", "data" -> element.textContent
        "integer" -> element.textContent.trim().toLongOrNull()
        "real" -> element.textContent.trim().toDoubleOrNull()
        "true" -> true
        "false" -> false
        else -> element.textContent
    }

    private fun parseBinary(bytes: ByteArray): Any? {
        val trailer = bytes.size - 32
        if (trailer < 8) return null
        val offsetSize = bytes[trailer + 6].toInt() and 0xFF
        val refSize = bytes[trailer + 7].toInt() and 0xFF
        val objectCount = readLong(bytes, trailer + 8, 8)
        val topObject = readLong(bytes, trailer + 16, 8)
        val offsetTable = readLong(bytes, trailer + 24, 8)
        if (objectCount <= 0 || objectCount > 1_000_000) return null
        val offsets = LongArray(objectCount.toInt()) {
            readLong(bytes, (offsetTable + it * offsetSize).toInt(), offsetSize)
        }
        val cache = HashMap<Int, Any?>()

        fun readObject(index: Int): Any? {
            if (index < 0 || index >= offsets.size) return null
            cache[index]?.let { return it }
            val offset = offsets[index].toInt()
            if (offset >= bytes.size) return null
            val marker = bytes[offset].toInt() and 0xFF
            val type = marker shr 4
            val info = marker and 0x0F
            var position = offset + 1

            fun length(): Int {
                if (info != 0x0F) return info
                val lengthMarker = bytes[position].toInt() and 0xFF
                val size = 1 shl (lengthMarker and 0x0F)
                val value = readLong(bytes, position + 1, size).toInt()
                position += 1 + size
                return value
            }

            val result: Any? = when (type) {
                0x0 -> when (info) {
                    0x08 -> false
                    0x09 -> true
                    else -> null
                }
                0x1 -> readLong(bytes, position, 1 shl info)
                0x2 -> when (info) {
                    2 -> java.lang.Float.intBitsToFloat(
                        readLong(bytes, position, 4).toInt()
                    )
                    3 -> java.lang.Double.longBitsToDouble(readLong(bytes, position, 8))
                    else -> null
                }
                0x4 -> {
                    val count = length()
                    bytes.copyOfRange(position, position + count)
                }
                0x5 -> {
                    val count = length()
                    String(bytes, position, count, Charsets.US_ASCII)
                }
                0x6 -> {
                    val count = length()
                    String(bytes, position, count * 2, Charsets.UTF_16BE)
                }
                0xA -> {
                    val count = length()
                    (0 until count).map {
                        readObject(
                            readLong(bytes, position + it * refSize, refSize).toInt()
                        )
                    }
                }
                0xD -> {
                    val count = length()
                    val map = LinkedHashMap<String, Any?>()
                    for (i in 0 until count) {
                        val key = readObject(
                            readLong(bytes, position + i * refSize, refSize).toInt()
                        ) as? String ?: continue
                        map[key] = readObject(
                            readLong(
                                bytes,
                                position + (count + i) * refSize,
                                refSize
                            ).toInt()
                        )
                    }
                    map
                }
                else -> null
            }
            cache[index] = result
            return result
        }

        return readObject(topObject.toInt())
    }

    private fun readLong(bytes: ByteArray, offset: Int, size: Int): Long {
        var value = 0L
        for (i in 0 until size) {
            value = (value shl 8) or (bytes[offset + i].toLong() and 0xFF)
        }
        return value
    }
}
