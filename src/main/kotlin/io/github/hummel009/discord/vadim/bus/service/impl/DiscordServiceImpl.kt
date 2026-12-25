package io.github.hummel009.discord.vadim.bus.service.impl

import io.github.hummel009.discord.vadim.ApiHolder
import io.github.hummel009.discord.vadim.bean.GuildData
import io.github.hummel009.discord.vadim.bus.bean.FileWrapper
import io.github.hummel009.discord.vadim.bus.bean.MessageWrapper
import io.github.hummel009.discord.vadim.bus.service.DiscordService
import io.github.hummel009.discord.vadim.bus.utils.FileType
import io.github.hummel009.discord.vadim.dao.FileDao
import io.github.hummel009.discord.vadim.factory.DaoFactory
import io.github.hummel009.discord.vadim.utils.I18n
import io.github.hummel009.discord.vadim.utils.getMessageChannelById
import net.dv8tion.jda.api.entities.Message
import net.dv8tion.jda.api.events.message.MessageReceivedEvent
import org.telegram.telegrambots.meta.api.methods.ParseMode
import org.telegram.telegrambots.meta.api.methods.send.*
import org.telegram.telegrambots.meta.api.objects.InputFile
import org.telegram.telegrambots.meta.api.objects.ReplyParameters
import org.telegram.telegrambots.meta.api.objects.media.*
import java.io.InputStream
import java.net.URI

class DiscordServiceImpl : DiscordService {
	private val fileDao: FileDao = DaoFactory.fileDao

	override fun receive(event: MessageReceivedEvent): MessageWrapper {
		fun openLimitedStream(url: String, size: Int): InputStream? =
			size.takeIf { it <= 19_999_999 }?.let {
				runCatching {
					URI(url).toURL().openStream()
				}.getOrNull()
			}

		fun Message.Attachment.wrapFile(): FileWrapper? {
			val fileExtension = this.fileExtension?.lowercase()

			return when {
				listOf("png", "jpg", "jpeg", "webp", "svg", "tiff").any {
					fileExtension?.lowercase() == it
				} -> openLimitedStream(this.url, this.size)?.let {
					FileWrapper(it, fileExtension, FileType.PHOTO, this.isSpoiler)
				}

				listOf("mp4", "mpg", "mpeg", "webm", "mov", "avi").any {
					fileExtension?.lowercase() == it
				} -> openLimitedStream(this.url, this.size)?.let {
					FileWrapper(it, fileExtension, FileType.VIDEO, this.isSpoiler)
				}

				listOf("mp3").any {
					fileExtension?.lowercase() == it
				} -> openLimitedStream(this.url, this.size)?.let {
					FileWrapper(it, fileExtension, FileType.AUDIO, this.isSpoiler)
				}

				listOf("ogg").any {
					fileExtension?.lowercase() == it
				} -> openLimitedStream(this.url, this.size)?.let {
					FileWrapper(it, fileExtension, FileType.VOICE, this.isSpoiler)
				}

				listOf("gif").any {
					fileExtension?.lowercase() == it
				} -> openLimitedStream(this.url, this.size)?.let {
					FileWrapper(it, fileExtension, FileType.GIF, this.isSpoiler)
				}

				else -> openLimitedStream(this.url, this.size)?.let {
					FileWrapper(it, fileExtension, FileType.DOC, this.isSpoiler)
				}
			}
		}

		fun Message.wrap(fileWrappers: List<FileWrapper?>): MessageWrapper = MessageWrapper(
			this.author.effectiveName,
			this.contentStripped,
			this.referencedMessage?.contentStripped,
			this.id,
			fileWrappers
		)

		return event.message.wrap(event.message.attachments.map { it.wrapFile() })
	}

	override fun send(m: MessageWrapper, selfId: Long, otherId: Long, guildData: GuildData) {
		fun sendSingleFw(fw: FileWrapper, chatId: Long, captionText: String, replyId: Int?) {
			val filePath = fw.allocateWithPath()
			try {
				val input = InputFile(fileDao.getFile(filePath))
				val reply = replyId?.let { ReplyParameters.builder().messageId(it).build() }
				val hasCaption = captionText.isNotEmpty()

				when (fw.fileType) {
					FileType.PHOTO -> ApiHolder.telegram.executeWithResult(
						SendPhoto.builder().chatId(chatId).photo(input).hasSpoiler(fw.isSpoiler).apply {
							if (hasCaption) {
								caption(captionText)
								parseMode(ParseMode.MARKDOWNV2)
							}
							reply?.let { replyParameters(it) }
						}.build()
					)

					FileType.VIDEO -> ApiHolder.telegram.executeWithResult(
						SendVideo.builder().chatId(chatId).video(input).hasSpoiler(fw.isSpoiler).apply {
							if (hasCaption) {
								caption(captionText)
								parseMode(ParseMode.MARKDOWNV2)
							}
							reply?.let { replyParameters(it) }
						}.build()
					)

					FileType.AUDIO -> ApiHolder.telegram.executeWithResult(
						SendAudio.builder().chatId(chatId).audio(input).apply {
							if (hasCaption) {
								caption(captionText)
								parseMode(ParseMode.MARKDOWNV2)
							}
							reply?.let { replyParameters(it) }
						}.build()
					)

					FileType.VOICE -> ApiHolder.telegram.executeWithResult(
						SendVoice.builder().chatId(chatId).voice(input).apply {
							if (hasCaption) {
								caption(captionText)
								parseMode(ParseMode.MARKDOWNV2)
							}
							reply?.let { replyParameters(it) }
						}.build()
					)

					FileType.GIF -> ApiHolder.telegram.executeWithResult(
						SendAnimation.builder().chatId(chatId).animation(input).hasSpoiler(fw.isSpoiler).apply {
							if (hasCaption) {
								caption(captionText)
								parseMode(ParseMode.MARKDOWNV2)
							}
							reply?.let { replyParameters(it) }
						}.build()
					)

					FileType.DOC -> ApiHolder.telegram.executeWithResult(
						SendDocument.builder().chatId(chatId).document(input).apply {
							if (hasCaption) {
								caption(captionText)
								parseMode(ParseMode.MARKDOWNV2)
							}
							reply?.let { replyParameters(it) }
						}.build()
					)

					else -> throw IllegalArgumentException("Unsupported file type: ${fw.fileType}")
				}
			} finally {
				fw.freeWithPath(filePath)
			}
		}

        fun sendBatchFw(fws: List<FileWrapper>, captionText: String, replyId: Int?) {
            if (fws.size == 1) {
                sendSingleFw(fws[0], otherId, captionText, replyId)
                return
            }

            val allocated = fws.map { fw ->
                val path = fw.allocateWithPath()
                val file = fileDao.getFile(path)
                check(file.exists()) { "not found: ${file.absolutePath}" }
                val bytes = file.readBytes()
                Triple(fw, path, bytes)
            }

            try {
                val media: List<InputMedia> = allocated.mapIndexed { index, [fw, _, bytes] ->
                    val caption = if (index == 0) captionText else null

                    val media = when (fw.fileType) {
                        FileType.PHOTO -> InputMediaPhoto(bytes.inputStream(), "file$index").also {
                            it.hasSpoiler = fw.isSpoiler
                        }
                        FileType.VIDEO -> InputMediaVideo(bytes.inputStream(), "file$index").also {
                            it.hasSpoiler = fw.isSpoiler
                        }
                        FileType.GIF -> InputMediaAnimation(bytes.inputStream(), "file$index").also {
                            it.hasSpoiler = fw.isSpoiler
                        }
                        FileType.AUDIO -> InputMediaAudio(bytes.inputStream(), "file$index")
                        FileType.DOC -> InputMediaDocument(bytes.inputStream(), "file$index")
                        else -> throw IllegalArgumentException("Unsupported file type for album: ${fw.fileType}")
                    }

                    if (!caption.isNullOrEmpty()) {
                        media.caption = caption
                        media.parseMode = ParseMode.MARKDOWNV2
                    }
                    media
                }

                ApiHolder.telegram.execute(SendMediaGroup.builder().apply {
                    chatId(otherId)
                    media.forEach { media(it) }
                    replyId?.let {
                        replyParameters(ReplyParameters.builder().messageId(it).build())
                    }
                }.build())
            } finally {
                allocated.forEach { [fw, path, _] -> fw.freeWithPath(path) }
            }
        }

		val discordChannel = ApiHolder.discord.getMessageChannelById(selfId) ?: return

		val fileWrappers = m.getFileWrappers()
		val validFiles = fileWrappers.filter { it.fileType != FileType.NULL }
		val nullFiles = fileWrappers.filter { it.fileType == FileType.NULL }

		val text = if (m.isCaption()) m.asCaption() else m.asMessage(true)
		var replyConsumed = false

		if (validFiles.isEmpty()) {
			val replyId = m.getReplyId()?.toInt()
			ApiHolder.telegram.execute(SendMessage.builder().apply {
				chatId(otherId)
				text(text)
				parseMode(ParseMode.MARKDOWNV2)
                if (replyId != null) {
                    replyParameters(ReplyParameters.builder().apply {
                        messageId(replyId)
                    }.build())
                }
			}.build())
		} else {
			val overflowParts = mutableListOf<String>()

			if (text.length > 1024) {
				val sub = text.split(1024)
				overflowParts.addAll(sub.dropLast(1))
			}

			overflowParts.forEach { part ->
				val replyId = if (!replyConsumed) m.getReplyId()?.toInt() else null
				if (replyId != null) {
					replyConsumed = true
				}
				ApiHolder.telegram.execute(SendMessage.builder().apply {
					chatId(otherId)
					text(part)
					parseMode(ParseMode.MARKDOWNV2)
					if (replyId != null) {
						replyParameters(ReplyParameters.builder().apply {
							messageId(replyId)
						}.build())
					}
				}.build())
			}

			val visual = validFiles.filter {
				it.fileType == FileType.PHOTO || it.fileType == FileType.VIDEO || it.fileType == FileType.GIF || it.fileType == FileType.DOC
			}
			val audio = validFiles.filter { it.fileType == FileType.AUDIO }
			val voice = validFiles.filter { it.fileType == FileType.VOICE }

			var isFirstBatch = true

			visual.chunked(10).forEach {
				val content = if (isFirstBatch) text else m.asCaption()
				val replyId = if (!replyConsumed) m.getReplyId()?.toInt() else null
				if (replyId != null) {
					replyConsumed = true
				}
				sendBatchFw(it, content, replyId)
				isFirstBatch = false
			}

			audio.chunked(10).forEach {
				val content = if (isFirstBatch) text else m.asCaption()
				val replyId = if (!replyConsumed) m.getReplyId()?.toInt() else null
				if (replyId != null) {
					replyConsumed = true
				}
				sendBatchFw(it, content, replyId)
				isFirstBatch = false
			}

			voice.forEach { fw ->
				val content = if (isFirstBatch) text else m.asCaption()
				val replyId = if (!replyConsumed) m.getReplyId()?.toInt() else null
				if (replyId != null) {
					replyConsumed = true
				}
				sendSingleFw(fw, otherId, content, replyId)
				isFirstBatch = false
			}
		}

		if (nullFiles.isNotEmpty()) {
			discordChannel.sendMessage(I18n.of("file_limit", guildData).s()).queue()
			ApiHolder.telegram.execute(SendMessage.builder().apply {
				chatId(otherId)
				text(m.asCaption() + "\n\n" + I18n.of("file_limit", guildData))
			}.build())
		}
	}

	private fun String.split(threshold: Int): List<String> {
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

		if (length <= threshold) {
			return listOf(this)
		}

		val parts = mutableListOf<String>()
		var remaining = this

		while (remaining.length > threshold) {
			val splitIndex = findSplitIndex(remaining, threshold)
			parts.add(remaining.take(splitIndex))
			remaining = remaining.substring(splitIndex).trimStart()
		}

		if (remaining.isNotEmpty()) {
			parts.add(remaining)
		}

		return parts
	}
}