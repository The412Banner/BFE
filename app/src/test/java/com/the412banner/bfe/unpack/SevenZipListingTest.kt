package com.the412banner.bfe.unpack

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Outputs of the bundled 7zz 24.08, `l -slt -p`. */
class SevenZipListingTest {
    private fun parse(text: String, ext: String = "7z") = SevenZip.parseListing(text.trimIndent().lineSequence(), ext)

    @Test fun `files are encrypted, the list is not`() {
        val i = parse(
            """
            Listing archive: e.7z
            --
            Path = e.7z
            Type = 7z
            Method = LZMA2:12 7zAES
            ----------
            Path = a.txt
            Size = 3
            Encrypted = +
            Method = LZMA2:12 7zAES:19
            """,
        )
        assertEquals("7z", i.type)
        assertEquals(1, i.entryCount)
        assertTrue(i.encrypted)
    }

    @Test fun `even the list is encrypted`() {
        val i = parse(
            """
            Listing archive: h.7z
            ERROR: h.7z : Cannot open encrypted archive. Wrong password?
            ERRORS:
            Headers Error
            """,
        )
        assertEquals("7z", i.type)
        assertTrue(i.encrypted)
    }

    @Test fun `an open archive and something else`() {
        assertFalse(parse("Path = a.zip\nType = zip\n----------\nPath = a.txt\nEncrypted = -", "zip").encrypted)
        assertNull(parse("ERROR: x.bin : Cannot open the file as archive", "bin").type)
    }

    @Test fun `wrong password is told apart from other errors`() {
        assertTrue(SevenZip.isPasswordError("ERROR: Data Error in encrypted file. Wrong password? : a.txt"))
        assertFalse(SevenZip.isPasswordError("ERROR: Data Error : a.txt"))
        assertFalse(SevenZip.isPasswordError("ERROR: CRC Failed : a.txt"))
    }
}
