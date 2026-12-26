package io.github.hummel009.discord.vadim.bus.bean

import io.github.hummel009.discord.vadim.bus.utils.FileType
import io.github.hummel009.discord.vadim.dao.FileDao
import io.github.hummel009.discord.vadim.factory.DaoFactory
import java.io.InputStream
import java.util.*

data class FileWrapper(
	private val fileStream: InputStream,
	private val fileExtension: String?,
	val fileType: FileType,
	val isSpoiler: Boolean?,
) {
	private val fileDao: FileDao = DaoFactory.fileDao

	fun allocateWithPath(): String {
		val tempFolderPath = "temp"
		val tempFilePath = "temp/${UUID.randomUUID()}.${fileExtension ?: "tmp"}"

		// FOLDER WITHOUT RECREATION IF EXISTS!
		fileDao.getFolder(tempFolderPath)

		fileDao.createEmptyFile(tempFilePath)

		return runCatching {
			fileDao.getFile(tempFilePath).outputStream().buffered().use { output ->
				fileStream.buffered().use { input ->
					input.copyTo(output, 1024 * 1024)
				}
			}
			tempFilePath
		}.onFailure { e ->
			e.printStackTrace()

			runCatching {
				fileDao.removeFile(tempFilePath)
			}.onFailure {}
		}.getOrElse {
			throw RuntimeException("Failed to create allocated file", it)
		}
	}

	fun freeByPath(tempFilePath: String) {
		runCatching {
			fileDao.removeFile(tempFilePath)
		}.onFailure { e ->
			e.printStackTrace()

			runCatching {
				fileDao.removeFile(tempFilePath)
			}.onFailure {}
		}.getOrElse {
			throw RuntimeException("Failed to remove allocated file", it)
		}
	}
}