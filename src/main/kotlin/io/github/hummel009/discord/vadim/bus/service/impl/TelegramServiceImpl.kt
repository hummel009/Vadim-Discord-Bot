package io.github.hummel009.discord.vadim.bus.service.impl

import io.github.hummel009.discord.vadim.ApiHolder
import io.github.hummel009.discord.vadim.bean.GuildData
import io.github.hummel009.discord.vadim.bus.bean.FileWrapper
import io.github.hummel009.discord.vadim.bus.bean.MessageWrapper
import io.github.hummel009.discord.vadim.bus.service.TelegramService
import io.github.hummel009.discord.vadim.bus.utils.FileType
import io.github.hummel009.discord.vadim.dao.FileDao
import io.github.hummel009.discord.vadim.factory.DaoFactory
import io.github.hummel009.discord.vadim.utils.I18n
import io.github.hummel009.discord.vadim.utils.config
import io.github.hummel009.discord.vadim.utils.getMessageChannelById
import net.dv8tion.jda.api.utils.FileUpload
import org.telegram.telegrambots.meta.api.methods.GetFile
import org.telegram.telegrambots.meta.api.methods.send.SendMessage
import org.telegram.telegrambots.meta.api.objects.Update
import java.io.InputStream
import java.net.URI

class TelegramServiceImpl : TelegramService {
	private val fileDao: FileDao = DaoFactory.fileDao

	override fun receive(update: Update): MessageWrapper {
		val fileWrappers = mutableListOf<FileWrapper?>()

		fun makeAndPushWrapper(fileId: String, fileSize: Long, fileExtension: String?, fileType: FileType) {
            val stream = fileSize.takeIf { it <= 9_999_999 }?.let {
                runCatching {
                    val url = ApiHolder.telegram.execute(GetFile(fileId)).getFileUrl(config.telegramToken)
                    URI(url).toURL().openStream()
                }.getOrNull()
            }
            val wrapper = stream?.let {
                FileWrapper(it, fileExtension, fileType, update.message.hasMediaSpoiler)
            }
            fileWrappers.add(wrapper)
        }

		when {
			update.message.photo != null -> {
				val photo = update.message.photo.last()
				makeAndPushWrapper(photo.fileId, photo.fileSize.toLong(), "jpg", FileType.PHOTO)
			}
			update.message.video != null -> {
				val video = update.message.video
				makeAndPushWrapper(video.fileId, video.fileSize, "mp4", FileType.VIDEO)
			}
			update.message.audio != null -> {
				val audio = update.message.audio
                makeAndPushWrapper(audio.fileId, audio.fileSize, "mp3", FileType.AUDIO)
			}
			update.message.voice != null -> {
				val voice = update.message.voice
                makeAndPushWrapper(voice.fileId, voice.fileSize, "ogg", FileType.VOICE)
			}
			update.message.animation != null -> {
				val animation = update.message.animation
                makeAndPushWrapper(animation.fileId, animation.fileSize, "mp4", FileType.GIF)
			}
			update.message.document != null -> {
				val doc = update.message.document
                makeAndPushWrapper(doc.fileId, doc.fileSize, doc.fileName.ext(), FileType.DOC)
			}
            else -> {}
        }

		return MessageWrapper(
			(update.message.from.userName ?: listOfNotNull(
				update.message.from.firstName, update.message.from.lastName
			).joinToString("_")),
			update.message.text ?: update.message.caption ?: "",
			update.message.replyToMessage?.text ?: update.message.replyToMessage?.caption,
			update.message.messageId.toString(),
			fileWrappers
		)
	}

	override fun send(m: MessageWrapper, selfId: Long, otherId: Long, guildData: GuildData) {
		val discordChannel = ApiHolder.discord.getMessageChannelById(otherId) ?: return

		if (!m.isCaption()) {
			val parts = m.asMessage().split()
			parts.forEachIndexed { index, part ->
				discordChannel.sendMessage(part).apply {
					if (index == 0) {
						m.getReplyId()?.let {
							setMessageReference(it)
						}
					}
					queue()
				}
			}
		}

		for (fw in m.getFileWrappers()) {
			when (fw.fileType) {
				FileType.PHOTO, FileType.VIDEO, FileType.AUDIO, FileType.VOICE, FileType.GIF, FileType.DOC -> {
					val filePath = fw.allocateWithPath()
					val file = fileDao.getFile(filePath)

					val fileName = if (fw.isSpoiler == true) "SPOILER_${file.name}" else file.name
					discordChannel.sendFiles(FileUpload.fromData(file, fileName)).setContent(m.asCaption()).queue {
						fw.freeWithPath(filePath)
					}
				}

				FileType.NULL -> {
					ApiHolder.telegram.execute(SendMessage.builder().apply {
						chatId(selfId)
						text(I18n.of("file_limit", guildData).s())
					}.build())

					discordChannel.sendMessage(m.asCaption() + "\n\n" + I18n.of("file_limit", guildData)).queue()
				}
			}
		}
	}

	private fun String.ext(): String? {
		val i = lastIndexOf('.')

		return if (i != -1 && i < length - 1) substring(i + 1) else null
	}

	private fun String.split(): List<String> {
		fun findSplitIndex(text: String, maxLength: Int): Int {
			val textToCheck = text.take(maxLength)

			val lastParagraph = textToCheck.lastIndexOf("\n\n")
			if (lastParagraph > 0 && lastParagraph < maxLength - 10) {
				return lastParagraph + 2
			}

			val lastDotSpace = textToCheck.lastIndexOf(". ")
			if (lastDotSpace > 0 && lastDotSpace < maxLength - 5) {
				return lastDotSpace + 2
			}

			val punctuationPattern = "[!?;:] ".toRegex()
			val match = punctuationPattern.findAll(textToCheck).lastOrNull { it.range.last < maxLength - 5 }
			if (match != null) {
				return match.range.last + 1
			}

			val lastSpace = textToCheck.lastIndexOf(' ')
			if (lastSpace > 0 && lastSpace < maxLength - 5) {
				return lastSpace + 1
			}

			return maxLength
		}

		if (length <= 1999) {
			return listOf(this)
		}

		val parts = mutableListOf<String>()
		var remaining = this

		while (remaining.length > 1999) {
			val splitIndex = findSplitIndex(remaining, 1999)
			parts.add(remaining.take(splitIndex))
			remaining = remaining.substring(splitIndex).trimStart()
		}

		if (remaining.isNotEmpty()) {
			parts.add(remaining)
		}

		return parts
	}
}