package com.the412banner.bfe.storage

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShizukuFilesTest {
    @Test fun `only the two closed folders can be worked on`() {
        assertTrue(ShizukuFiles.allowed("/storage/emulated/0/Android/data"))
        assertTrue(ShizukuFiles.allowed("/storage/emulated/0/Android/obb/com.game/main.1.com.game.obb"))
        assertTrue(ShizukuFiles.allowed("/storage/7B7F-E3AA/Android/data/com.game/files"))
        assertFalse(ShizukuFiles.allowed("/storage/emulated/0/Android/media/x"))
        assertFalse(ShizukuFiles.allowed("/storage/emulated/0/Android/database"))
        assertFalse(ShizukuFiles.allowed("/storage/emulated/0/DCIM"))
        assertFalse(ShizukuFiles.allowed("/data/data/com.game"))
        assertFalse(ShizukuFiles.allowed("/storage/emulated/0/Android/data/../../DCIM"))
    }

    @Test fun `the folders themselves are not renamed or deleted`() {
        assertTrue(ShizukuFiles.isTop("/storage/emulated/0/Android/data"))
        assertTrue(ShizukuFiles.isTop("/storage/emulated/0/Android/obb/"))
        assertFalse(ShizukuFiles.isTop("/storage/emulated/0/Android/data/com.game"))
    }
}
