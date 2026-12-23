package com.the412banner.bfe.unpack

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SplitUnpackTest {
    private val mb = 1L shl 20

    private fun file(name: String, size: Long, extra: String = "", method: String = "Deflate") =
        "Path = $name\nFolder = -\nSize = $size\nPacked Size = 1\nAttributes = -rw-r--r--\nEncrypted = -\n${extra}Method = $method\n\n"

    private fun listing(entries: String, type: String = "zip", header: String = "") =
        "\n7-Zip (a) 24.08\n\nListing archive: x\n\n--\nPath = /x/a.zip\nType = $type\n${header}Physical Size = 5\n\n----------\n$entries".lineSequence()

    @Test fun everyFileGoesToExactlyOnePartAndTheLoadIsEven() {
        val names = (1..50).map { "dir/f$it.bin" }
        val p = SplitUnpack.plan(listing("Path = dir\nFolder = +\nSize = 0\nAttributes = D drwxr-xr-x\n\n" + names.joinToString("") { file(it, 4 * mb) }), 8)!!
        assertEquals(8, p.parts.size)
        assertEquals(names.sorted(), p.parts.flatten().sorted())
        assertEquals(listOf("dir"), p.folders)
        assertEquals(200 * mb, p.weights.sum())
        assertTrue(p.weights.max() - p.weights.min() <= 4 * mb)
    }

    @Test fun oneGoWhenSplittingCantHelpOrIsntSafe() {
        val two = file("a", 40 * mb) + file("b", 40 * mb)
        assertNotNull(SplitUnpack.plan(listing(two), 8))
        assertNull("one core", SplitUnpack.plan(listing(two), 1))
        assertNull("7z", SplitUnpack.plan(listing(two, type = "7z"), 8))
        assertNull("small", SplitUnpack.plan(listing(file("a", mb) + file("b", mb)), 8))
        assertNull("one big file", SplitUnpack.plan(listing(file("a", 900 * mb) + file("b", mb)), 8))
        assertNull("same name", SplitUnpack.plan(listing(two + file("A", mb)), 8))
        assertNull("escape", SplitUnpack.plan(listing(two + file("../c", mb)), 8))
        assertNull("absolute", SplitUnpack.plan(listing(two + file("/c", mb)), 8))
        assertNull("trailing space", SplitUnpack.plan(listing(two + file("c ", mb)), 8))
        assertNull("link", SplitUnpack.plan(listing(two + "Path = l\nFolder = -\nSize = 3\nAttributes = lrwxrwxrwx\n\n"), 8))
        assertNull("password", SplitUnpack.plan(listing(two + "Path = c\nFolder = -\nSize = 3\nEncrypted = +\n\n"), 8))
    }

    @Test fun rarOnlyWhenNotSolidAndTheDictionariesFitInMemory() {
        val e = (1..8).joinToString("") { file("f$it", 40 * mb, method = "v5:128M:m3") }
        assertEquals(8, SplitUnpack.plan(listing(e, "Rar5", "Solid = -\n"), 8)!!.parts.size)
        assertNull(SplitUnpack.plan(listing(e, "Rar5", "Solid = +\n"), 8))
        assertEquals(3, SplitUnpack.plan(listing(e, "Rar5", "Solid = -\n"), 8, freeRam = 1000 * mb)!!.parts.size)
        assertNull(SplitUnpack.plan(listing(e, "Rar5", "Solid = -\n"), 8, freeRam = 200 * mb))
    }

    @Test fun foldersTheArchiveDoesntListAreMadeToo() {
        assertEquals(listOf("a", "a/b", "a/b/c"), SplitUnpack.plan(listing(file("a/b/c/1", 40 * mb) + file("a/2", 40 * mb)), 8)!!.folders)
    }

    @Test fun dictionaries() {
        assertEquals(0L, SplitUnpack.dictionaryOf("Deflate"))
        assertEquals(0L, SplitUnpack.dictionaryOf("Store"))
        assertEquals(128 * mb, SplitUnpack.dictionaryOf("v5:128M:m3"))
        assertEquals(16 * mb, SplitUnpack.dictionaryOf("LZMA:24"))
        assertEquals(64 * mb, SplitUnpack.dictionaryOf("BZip2"))
    }

    @Test fun sdCards() {
        assertTrue(SplitUnpack.isRemovable("/storage/7B7F-E3AA/x"))
        assertTrue(SplitUnpack.isRemovable("/mnt/media_rw/7B7F-E3AA"))
        assertFalse(SplitUnpack.isRemovable("/storage/emulated/0/Download"))
        assertFalse(SplitUnpack.isRemovable("/data/data/x"))
    }
}
