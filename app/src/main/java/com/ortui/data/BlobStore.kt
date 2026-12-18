// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.data

import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest

/**
 * Content-addressed storage for imported images.
 *
 * Every imported package used to keep its own copy of system.img / vendor.img / boot.img,
 * and two builds of the same vendor ROM duplicated 4–8 GB. Here the bytes live once, under
 * their SHA-256, and each package is a small manifest of links. Importing a file that is
 * already present costs a manifest line, not a copy; deleting a package drops only the blobs
 * whose reference count reached zero.
 *
 * Files are stored as `<sha>.blob` with a `.ref` file holding the packages that point at it.
 * The store refuses to grow past the budget: [put] returns null and the caller reports it.
 */
object BlobStore {

    private const val CHUNK = 1 shl 20

    fun root(context: android.content.Context): File =
        File(context.filesDir, "blobs").apply { mkdirs() }

    private fun blob(context: android.content.Context, sha: String) = File(root(context), "$sha.blob")

    private fun refs(context: android.content.Context, sha: String) = File(root(context), "$sha.ref")

    fun has(context: android.content.Context, sha: String): Boolean = blob(context, sha).isFile

    fun size(context: android.content.Context): Long =
        root(context).listFiles { f -> f.name.endsWith(".blob") }?.sumOf { it.length() } ?: 0L

    /** Copies `source` in once and returns its digest, or null when the budget is exhausted. */
    fun put(context: android.content.Context, source: File, owner: String, budget: Long): String? {
        if (!source.isFile) return null
        val sha = digest(source) ?: return null
        val target = blob(context, sha)
        if (target.isFile) {
            addRef(context, sha, owner)
            return sha
        }
        if (size(context) + source.length() > budget) return null
        val part = File(target.path + ".part")
        runCatching {
            source.inputStream().use { input ->
                part.outputStream().use { output ->
                    val buffer = ByteArray(CHUNK)
                    while (true) {
                        val n = input.read(buffer)
                        if (n <= 0) break
                        output.write(buffer, 0, n)
                    }
                }
            }
            if (!part.renameTo(target)) error("cannot place blob")
        }.onFailure {
            part.delete()
            return null
        }
        addRef(context, sha, owner)
        return sha
    }

    /** Links an existing blob to another package. */
    fun addRef(context: android.content.Context, sha: String, owner: String) {
        val file = refs(context, sha)
        val owners = readRefs(file).toMutableSet()
        if (owners.add(owner)) writeRefs(file, owners)
    }

    /** Drops an owner; the blob goes when nothing points at it. */
    fun release(context: android.content.Context, sha: String, owner: String): Boolean {
        val file = refs(context, sha)
        val owners = readRefs(file).toMutableSet()
        owners.remove(owner)
        if (owners.isEmpty()) {
            file.delete()
            return blob(context, sha).delete()
        }
        writeRefs(file, owners)
        return false
    }

    fun owners(context: android.content.Context, sha: String): Set<String> = readRefs(refs(context, sha))

    /**
     * Removes blobs no manifest references — the leftovers of a cancelled import or of the
     * versions before this store existed. Returns the bytes freed.
     */
    fun gc(context: android.content.Context, liveShas: Set<String>): Long {
        var freed = 0L
        root(context).listFiles()?.forEach { file ->
            val name = file.name
            if (name.endsWith(".part")) {
                freed += file.length()
                file.delete()
            } else if (name.endsWith(".blob")) {
                val sha = name.removeSuffix(".blob")
                if (sha !in liveShas) {
                    freed += file.length()
                    file.delete()
                    refs(context, sha).delete()
                }
            } else if (name.endsWith(".ref")) {
                val sha = name.removeSuffix(".ref")
                if (readRefs(file).isEmpty()) {
                    file.delete()
                    blob(context, sha).takeIf { sha !in liveShas }?.delete()
                }
            }
        }
        return freed
    }

    private fun readRefs(file: File): Set<String> =
        if (!file.isFile) emptySet()
        else file.readLines().map { it.trim() }.filter { it.isNotEmpty() }.toSet()

    private fun writeRefs(file: File, owners: Set<String>) {
        if (owners.isEmpty()) file.delete() else file.writeText(owners.joinToString("\n"))
    }

    fun digest(file: File): String? = runCatching {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(CHUNK)
            while (true) {
                val n = input.read(buffer)
                if (n <= 0) break
                md.update(buffer, 0, n)
            }
        }
        md.digest().joinToString("") { "%02x".format(it) }
    }.getOrNull()

    /** Verifies a blob against its name before it is used as a boot image. */
    fun verify(context: android.content.Context, sha: String): Boolean {
        val file = blob(context, sha)
        return file.isFile && digest(file) == sha
    }

    /** Reads a blob without copying it out; callers that need a File use [materialize]. */
    fun open(context: android.content.Context, sha: String): RandomAccessFile? =
        runCatching { RandomAccessFile(blob(context, sha), "r") }.getOrNull()

    /** A path for tools that insist on a file: hard link when the filesystem allows it. */
    fun materialize(context: android.content.Context, sha: String, into: File): File? {
        val source = blob(context, sha).takeIf { it.isFile } ?: return null
        if (into.exists()) return into
        into.parentFile?.mkdirs()
        return runCatching {
            java.nio.file.Files.createLink(into.toPath(), source.toPath())
            into
        }.recoverCatching {
            source.copyTo(into, overwrite = true)
        }.getOrNull()
    }
}
