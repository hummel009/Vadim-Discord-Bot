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
		val fileWrappers = event.message.attachments.map { it.wrapFile() }
		val messageWrapper = event.message.wrap(fileWrappers)
		return messageWrapper
	}

	override fun send(m: MessageWrapper, selfId: Long, destId: Long, guildData: GuildData) {
		fun sendSingleFileWrapper(fileWrapper: FileWrapper, captionText: String, replyId: Int?) {
			val filePath = fileWrapper.allocateWithPath()
			val file = fileDao.getFile(filePath)

			when (fileWrapper.fileType) {
				FileType.PHOTO -> ApiHolder.telegram.executeWithResult(
					SendPhoto.builder().apply {
						chatId(destId)
						photo(InputFile(file))
						hasSpoiler(fileWrapper.isSpoiler)
						if (captionText.isNotEmpty()) {
							caption(captionText)
							parseMode(ParseMode.MARKDOWNV2)
						}
						replyId?.let { replyParameters(ReplyParameters.builder().messageId(it).build()) }
					}.build()
				)

				FileType.VIDEO -> ApiHolder.telegram.executeWithResult(
					SendVideo.builder().apply {
						chatId(destId)
						video(InputFile(file))
						hasSpoiler(fileWrapper.isSpoiler)
						if (captionText.isNotEmpty()) {
							caption(captionText)
							parseMode(ParseMode.MARKDOWNV2)
						}
						replyId?.let { replyParameters(ReplyParameters.builder().messageId(it).build()) }
					}.build()
				)

				FileType.AUDIO -> ApiHolder.telegram.executeWithResult(
					SendAudio.builder().apply {
						chatId(destId)
						audio(InputFile(file))
						if (captionText.isNotEmpty()) {
							caption(captionText)
							parseMode(ParseMode.MARKDOWNV2)
						}
						replyId?.let { replyParameters(ReplyParameters.builder().messageId(it).build()) }
					}.build()
				)

				FileType.VOICE -> ApiHolder.telegram.executeWithResult(
					SendVoice.builder().apply {
						chatId(destId)
						voice(InputFile(file))
						if (captionText.isNotEmpty()) {
							caption(captionText)
							parseMode(ParseMode.MARKDOWNV2)
						}
						replyId?.let { replyParameters(ReplyParameters.builder().messageId(it).build()) }
					}.build()
				)

				FileType.GIF -> ApiHolder.telegram.executeWithResult(
					SendAnimation.builder().apply {
						chatId(destId)
						animation(InputFile(file))
						hasSpoiler(fileWrapper.isSpoiler)
						if (captionText.isNotEmpty()) {
							caption(captionText)
							parseMode(ParseMode.MARKDOWNV2)
						}
						replyId?.let { replyParameters(ReplyParameters.builder().messageId(it).build()) }
					}.build()
				)

				FileType.DOC -> ApiHolder.telegram.executeWithResult(
					SendDocument.builder().apply {
						chatId(destId)
						document(InputFile(file))
						if (captionText.isNotEmpty()) {
							caption(captionText)
							parseMode(ParseMode.MARKDOWNV2)
						}
						replyId?.let { replyParameters(ReplyParameters.builder().messageId(it).build()) }
					}.build()
				)

				FileType.SKIPPED -> throw Exception("Must not appear here")
			}

			fileWrapper.freeByPath(filePath)
		}

		fun sendBatchFileWrapper(fileWrappers: List<FileWrapper>, captionText: String, replyId: Int?) {
			if (fileWrappers.size == 1) {
				sendSingleFileWrapper(fileWrappers[0], captionText, replyId)
				return
			}

			val allocs = fileWrappers.map { AllocatedFile(it, it.allocateWithPath()) }

			val media = allocs.mapIndexed { index, alloc ->
				val file = fileDao.getFile(alloc.filePath)

				val media = when (alloc.fileWrapper.fileType) {
					FileType.PHOTO -> InputMediaPhoto(file, "file$index").also {
						it.hasSpoiler = alloc.fileWrapper.isSpoiler
					}

					FileType.VIDEO -> InputMediaVideo(file, "file$index").also {
						it.hasSpoiler = alloc.fileWrapper.isSpoiler
					}

					FileType.GIF -> InputMediaAnimation(file, "file$index").also {
						it.hasSpoiler = alloc.fileWrapper.isSpoiler
					}

					FileType.AUDIO -> InputMediaAudio(file, "file$index")

					FileType.DOC -> InputMediaDocument(file, "file$index")

					FileType.VOICE, FileType.SKIPPED -> throw Exception("Must not appear here")
				}

				if (index == 0) {
					media.caption = captionText
					media.parseMode = ParseMode.MARKDOWNV2
				}

				media
			}

			ApiHolder.telegram.execute(SendMediaGroup.builder().apply {
				chatId(destId)
				media.forEach {
					media(it)
				}
				replyId?.let { replyParameters(ReplyParameters.builder().messageId(it).build()) }
			}.build())

			allocs.forEach { it.fileWrapper.freeByPath(it.filePath) }
		}

		val discordChannel = ApiHolder.discord.getMessageChannelById(selfId) ?: return

		val fileWrappers = m.getFileWrappers().filter { it.fileType != FileType.SKIPPED }
		if (fileWrappers.isEmpty()) {
			val parts = m.asMessage().split(1024)
			if (!m.isCaption()) {
				parts.forEachIndexed { index, part ->
					ApiHolder.telegram.execute(SendMessage.builder().apply {
						chatId(destId)
						text(part)
						parseMode(ParseMode.MARKDOWNV2)
						if (index == 0) {
							m.getReplyId()?.let {
								replyParameters(ReplyParameters.builder().messageId(it.toInt()).build())
							}
						}
					}.build())
				}
			}
		} else {
			val parts = m.asMessage().split(1024)
			if (!m.isCaption()) {
				parts.dropLast(1).forEachIndexed { index, part ->
					ApiHolder.telegram.execute(SendMessage.builder().apply {
						chatId(destId)
						text(part)
						parseMode(ParseMode.MARKDOWNV2)
						if (index == 0) {
							m.getReplyId()?.let {
								replyParameters(ReplyParameters.builder().messageId(it.toInt()).build())
							}
						}
					}.build())
				}
			}

			val lastPart = parts.lastOrNull()

			val visual = fileWrappers.filter {
				it.fileType == FileType.PHOTO || it.fileType == FileType.VIDEO || it.fileType == FileType.GIF || it.fileType == FileType.DOC
			}
			val audio = fileWrappers.filter { it.fileType == FileType.AUDIO }
			val voice = fileWrappers.filter { it.fileType == FileType.VOICE }

			var isFirstBatch = true
			var replyConsumed = false

			visual.chunked(10).forEach {
				val content = if (isFirstBatch && !m.isCaption()) (lastPart ?: m.asCaption()) else m.asCaption()
				val replyId = if (!replyConsumed) m.getReplyId()?.toInt() else null
				replyId?.let { replyConsumed = true }
				sendBatchFileWrapper(it, content, replyId)
				isFirstBatch = false
			}

			audio.chunked(10).forEach {
				val content = if (isFirstBatch && !m.isCaption()) (lastPart ?: m.asCaption()) else m.asCaption()
				val replyId = if (!replyConsumed) m.getReplyId()?.toInt() else null
				replyId?.let { replyConsumed = true }
				sendBatchFileWrapper(it, content, replyId)
				isFirstBatch = false
			}

			voice.forEach {
				val content = if (isFirstBatch && !m.isCaption()) (lastPart ?: m.asCaption()) else m.asCaption()
				val replyId = if (!replyConsumed) m.getReplyId()?.toInt() else null
				replyId?.let { replyConsumed = true }
				sendSingleFileWrapper(it, content, replyId)
				isFirstBatch = false
			}
		}

		val hasSkippedFileWrappers = m.getFileWrappers().any { it.fileType == FileType.SKIPPED }
		if (hasSkippedFileWrappers) {
			discordChannel.sendMessage(I18n.of("file_limit", guildData).s()).queue()

			ApiHolder.telegram.execute(SendMessage.builder().apply {
				chatId(destId)
				text(m.asCaption() + "\n\n" + I18n.of("file_limit", guildData))
			}.build())
		}
	}

	private fun Message.wrap(fileWrappers: List<FileWrapper?>): MessageWrapper = MessageWrapper(
		author.effectiveName,
		contentStripped,
		referencedMessage?.contentStripped,
		id,
		fileWrappers.filterNotNull()
	)

	private fun Message.Attachment.wrapFile(): FileWrapper? {
		fun openLimitedStream(url: String, size: Int): InputStream? =
			size.takeIf { it <= 19_999_999 }?.let {
				runCatching {
					URI(url).toURL().openStream()
				}.getOrNull()
			}

		fun nullOrSkipped(size: Int): FileWrapper? {
			if (size > 19_999_999) {
				return FileWrapper(ByteArray(0).inputStream(), null, FileType.SKIPPED, false)
			}
			return null
		}

		val fileExtension = fileExtension?.lowercase()

		return when {
			listOf("png", "jpg", "jpeg", "webp", "svg", "tiff").any {
				fileExtension?.lowercase() == it
			} -> openLimitedStream(url, size)?.let {
				FileWrapper(it, fileExtension, FileType.PHOTO, isSpoiler)
			} ?: nullOrSkipped(size)

			listOf("mp4", "mpg", "mpeg", "webm", "mov", "avi").any {
				fileExtension?.lowercase() == it
			} -> openLimitedStream(url, size)?.let {
				FileWrapper(it, fileExtension, FileType.VIDEO, isSpoiler)
			} ?: nullOrSkipped(size)

			listOf("mp3").any {
				fileExtension?.lowercase() == it
			} -> openLimitedStream(url, size)?.let {
				FileWrapper(it, fileExtension, FileType.AUDIO, isSpoiler)
			} ?: nullOrSkipped(size)

			listOf("ogg").any {
				fileExtension?.lowercase() == it
			} -> openLimitedStream(url, size)?.let {
				FileWrapper(it, fileExtension, FileType.VOICE, isSpoiler)
			} ?: nullOrSkipped(size)

			listOf("gif").any {
				fileExtension?.lowercase() == it
			} -> openLimitedStream(url, size)?.let {
				FileWrapper(it, fileExtension, FileType.GIF, isSpoiler)
			} ?: nullOrSkipped(size)

			else -> openLimitedStream(url, size)?.let {
				FileWrapper(it, fileExtension, FileType.DOC, isSpoiler)
			} ?: nullOrSkipped(size)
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

	private data class AllocatedFile(
		val fileWrapper: FileWrapper, val filePath: String
	)
}