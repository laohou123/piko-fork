package dev.piko.shared.media.player

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class KeyframeBackupTest {
    private class FakeBackupIo : KeyframeBackupIo {
        class Node(val id: String, val name: String, val parentId: String?, val isFolder: Boolean, var bytes: ByteArray? = null)

        val nodes = mutableListOf<Node>()
        var failList = false
        private var seq = 0

        fun addFolder(parentId: String?, name: String): String {
            nodes.firstOrNull { it.parentId == parentId && it.name == name && it.isFolder }?.let { return it.id }
            val id = "f${seq++}"
            nodes += Node(id, name, parentId, true)
            return id
        }

        fun addFile(parentId: String, name: String, bytes: ByteArray): String {
            val id = "file${seq++}"
            nodes += Node(id, name, parentId, false, bytes)
            return id
        }

        fun fileNames(parentId: String): Set<String> =
            nodes.filter { it.parentId == parentId && !it.isFolder }.map { it.name }.toSet()

        override suspend fun ensureFolder(parentId: String?, name: String): String = addFolder(parentId, name)

        override suspend fun findFolder(parentId: String?, name: String): String? =
            nodes.firstOrNull { it.parentId == parentId && it.name == name && it.isFolder }?.id

        override suspend fun list(folderId: String): List<KeyframeCloudFile> {
            if (failList) throw IllegalStateException("network down")
            return nodes.filter { it.parentId == folderId && !it.isFolder }.map { KeyframeCloudFile(it.id, it.name) }
        }

        override suspend fun read(fileId: String): ByteArray = nodes.first { it.id == fileId }.bytes!!

        override suspend fun upload(folderId: String, name: String, bytes: ByteArray): String = addFile(folderId, name, bytes)

        override suspend fun delete(ids: List<String>) {
            nodes.removeAll { it.id in ids }
        }
    }

    private class InMemoryImageFiles : KeyframeImageFiles {
        private val files = mutableMapOf<String, ByteArray>()
        private fun key(mediaKey: String, markId: String) = "$mediaKey/$markId"

        override suspend fun read(mediaKey: String, markId: String): ByteArray? = files[key(mediaKey, markId)]
        override suspend fun write(mediaKey: String, markId: String, bytes: ByteArray) {
            files[key(mediaKey, markId)] = bytes
        }

        override suspend fun contains(mediaKey: String, markId: String): Boolean = key(mediaKey, markId) in files

        /** 测试约定：首字节为 0 的视为黑屏废图。 */
        override suspend fun isUsable(bytes: ByteArray): Boolean = bytes.isNotEmpty() && bytes[0] != 0.toByte()

        override suspend fun delete(mediaKey: String, markId: String) {
            files.remove(key(mediaKey, markId))
        }
    }

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Test
    fun `pull falls back to the legacy gcid thumbnail name and stores it under the current key`() = runBlocking {
        val io = FakeBackupIo()
        val root = io.addFolder(null, ".piko-marks")
        val thumbs = io.addFolder(root, "thumbs")
        val mark = KeyframeMark(id = "1000-1", positionMillis = 60_000L, createdAtMillis = 1L, hasImage = true)
        io.addFile(
            root,
            "kf-VP8fileId.json",
            json.encodeToString(
                KeyframeBackupFile.serializer(),
                KeyframeBackupFile(fileId = "VP8fileId", gcid = "VP8gcid", updatedAtMillis = 1L, marks = listOf(mark)),
            ).encodeToByteArray(),
        )
        io.addFile(thumbs, "t-VP8gcid-1000-1.jpg", byteArrayOf(1, 2, 3))

        val images = InMemoryImageFiles()
        val scope = CoroutineScope(SupervisorJob())
        try {
            val backup = KeyframeBackup(io = { io }, scope = scope, imageFiles = { images })
            val merged = backup.pull("VP8fileId", "VP8gcid", emptyList())
            assertEquals(listOf(mark), merged)
            assertTrue(images.contains("VP8fileId", "1000-1"), "legacy gcid thumbnail should be downloaded under the fileId key")
            assertContentEquals(byteArrayOf(1, 2, 3), images.read("VP8fileId", "1000-1"))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `pull uploads a local thumbnail that is missing from the cloud`() = runBlocking {
        val io = FakeBackupIo()
        val root = io.addFolder(null, ".piko-marks")
        val thumbs = io.addFolder(root, "thumbs")
        val mark = KeyframeMark(id = "2000-2", positionMillis = 90_000L, createdAtMillis = 2L, hasImage = true)
        io.addFile(
            root,
            "kf-VP8fileId.json",
            json.encodeToString(
                KeyframeBackupFile.serializer(),
                KeyframeBackupFile(fileId = "VP8fileId", updatedAtMillis = 1L, marks = listOf(mark)),
            ).encodeToByteArray(),
        )

        val images = InMemoryImageFiles()
        images.write("VP8fileId", "2000-2", byteArrayOf(9, 8, 7))
        val scope = CoroutineScope(SupervisorJob())
        try {
            val backup = KeyframeBackup(io = { io }, scope = scope, imageFiles = { images })
            backup.pull("VP8fileId", null, listOf(mark))
            assertTrue(
                "t-VP8fileId-2000-2.jpg" in io.fileNames(thumbs),
                "missing cloud thumbnail should be uploaded from the local copy, got ${io.fileNames(thumbs)}",
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `fetchImage downloads a cloud thumbnail on demand and reports miss when absent`() = runBlocking {
        val io = FakeBackupIo()
        val root = io.addFolder(null, ".piko-marks")
        val thumbs = io.addFolder(root, "thumbs")
        io.addFile(thumbs, "t-VP8fileId-3000-3.jpg", byteArrayOf(4, 5, 6))

        val images = InMemoryImageFiles()
        val scope = CoroutineScope(SupervisorJob())
        try {
            val backup = KeyframeBackup(io = { io }, scope = scope, imageFiles = { images })
            assertEquals(
                CloudImageFetchResult.DOWNLOADED,
                backup.fetchImage("VP8fileId", "VP8gcid", "3000-3"),
            )
            assertContentEquals(byteArrayOf(4, 5, 6), images.read("VP8fileId", "3000-3"))
            assertEquals(
                CloudImageFetchResult.ABSENT,
                backup.fetchImage("VP8fileId", "VP8gcid", "4000-4"),
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `fetchImage reports FAILED rather than ABSENT when the cloud cannot be reached`() = runBlocking {
        val io = FakeBackupIo()
        io.addFolder(null, ".piko-marks")
        val images = InMemoryImageFiles()
        val scope = CoroutineScope(SupervisorJob())
        try {
            val backup = KeyframeBackup(io = { io }, scope = scope, imageFiles = { images })
            io.failList = true
            assertEquals(
                CloudImageFetchResult.FAILED,
                backup.fetchImage("VP8fileId", null, "5000-5"),
                "network failure must not be treated as confirmed absent",
            )
            io.failList = false
            assertEquals(
                CloudImageFetchResult.ABSENT,
                backup.fetchImage("VP8fileId", null, "5000-5"),
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `fetchImage refreshes a stale thumbnail index before reporting absent`() = runBlocking {
        val io = FakeBackupIo()
        val root = io.addFolder(null, ".piko-marks")
        val thumbs = io.addFolder(root, "thumbs")
        val images = InMemoryImageFiles()
        val scope = CoroutineScope(SupervisorJob())
        try {
            val backup = KeyframeBackup(io = { io }, scope = scope, imageFiles = { images })
            // 首次列目录时云端还没有这张图，清单被缓存
            assertEquals(CloudImageFetchResult.ABSENT, backup.fetchImage("VP8fileId", null, "6000-6"))
            // 另一台设备随后上传了这张图
            io.addFile(thumbs, "t-VP8fileId-6000-6.jpg", byteArrayOf(7, 8, 9))
            assertEquals(
                CloudImageFetchResult.DOWNLOADED,
                backup.fetchImage("VP8fileId", null, "6000-6"),
            )
            assertContentEquals(byteArrayOf(7, 8, 9), images.read("VP8fileId", "6000-6"))
        } finally {
            scope.cancel()
        }
    }
    @Test
    fun `fetchImage rejects a blank cloud thumbnail, deletes it and reports absent`() = runBlocking {
        val io = FakeBackupIo()
        val root = io.addFolder(null, ".piko-marks")
        val thumbs = io.addFolder(root, "thumbs")
        io.addFile(thumbs, "t-VP8fileId-7000-7.jpg", byteArrayOf(0, 0, 0))

        val images = InMemoryImageFiles()
        val scope = CoroutineScope(SupervisorJob())
        try {
            val backup = KeyframeBackup(io = { io }, scope = scope, imageFiles = { images })
            assertEquals(
                CloudImageFetchResult.ABSENT,
                backup.fetchImage("VP8fileId", null, "7000-7"),
                "a blank cloud thumbnail must be treated as missing so the player can recapture",
            )
            assertTrue(!images.contains("VP8fileId", "7000-7"), "blank cloud thumbnail must not be written locally")
            assertTrue("t-VP8fileId-7000-7.jpg" !in io.fileNames(thumbs), "blank cloud thumbnail should be removed from the cloud")
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `fetchImage discards a blank local thumbnail and fetches the good cloud copy`() = runBlocking {
        val io = FakeBackupIo()
        val root = io.addFolder(null, ".piko-marks")
        val thumbs = io.addFolder(root, "thumbs")
        io.addFile(thumbs, "t-VP8fileId-8000-8.jpg", byteArrayOf(4, 5, 6))

        val images = InMemoryImageFiles()
        images.write("VP8fileId", "8000-8", byteArrayOf(0, 0, 0))
        val scope = CoroutineScope(SupervisorJob())
        try {
            val backup = KeyframeBackup(io = { io }, scope = scope, imageFiles = { images })
            assertEquals(
                CloudImageFetchResult.DOWNLOADED,
                backup.fetchImage("VP8fileId", null, "8000-8"),
            )
            assertContentEquals(byteArrayOf(4, 5, 6), images.read("VP8fileId", "8000-8"))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `fetchImage drops a blank local thumbnail and reports absent when the cloud has none`() = runBlocking {
        val io = FakeBackupIo()
        io.addFolder(null, ".piko-marks")
        val images = InMemoryImageFiles()
        images.write("VP8fileId", "9000-9", byteArrayOf(0, 0, 0))
        val scope = CoroutineScope(SupervisorJob())
        try {
            val backup = KeyframeBackup(io = { io }, scope = scope, imageFiles = { images })
            assertEquals(
                CloudImageFetchResult.ABSENT,
                backup.fetchImage("VP8fileId", null, "9000-9"),
            )
            assertTrue(!images.contains("VP8fileId", "9000-9"), "blank local thumbnail must be discarded")
        } finally {
            scope.cancel()
        }
    }
}
