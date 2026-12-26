package io.github.hummel009.discord.vadim.bus.service.impl

import io.github.hummel009.discord.vadim.ApiHolder
import io.github.hummel009.discord.vadim.bean.GuildData
import io.github.hummel009.discord.vadim.bus.bean.FileWrapper
import io.github.hummel009.discord.vadim.bus.bean.MessageWrapper
import io.github.hummel009.discord.vadim.bus.service.TelegramService
import io.github.hummel009.discord.vadim.bus.utils.FileType
import io.github.hummel009.discord.vadim.bus.utils.MediaGroupCollector
import io.github.hummel009.discord.vadim.dao.FileDao
import io.github.hummel009.discord.vadim.factory.DaoFactory
import io.github.hummel009.discord.vadim.factory.ServiceFactory
import io.github.hummel009.discord.vadim.service.DataService
import io.github.hummel009.discord.vadim.utils.I18n
import io.github.hummel009.discord.vadim.utils.config
import io.github.hummel009.discord.vadim.utils.getMessageChannelById
import net.dv8tion.jda.api.utils.FileUpload
import org.telegram.telegrambots.meta.api.methods.GetFile
import org.telegram.telegrambots.meta.api.methods.send.SendMessage
import org.telegram.telegrambots.meta.api.objects.Update
import org.telegram.telegrambots.meta.api.objects.message.Message
import java.io.InputStream
import java.net.URI

class TelegramServiceImpl : TelegramService {
	private val fileDao: FileDao = DaoFactory.fileDao

	private val dataService: DataService = ServiceFactory.dataService

	private val collector: MediaGroupCollector = MediaGroupCollector { key, updates ->
		fun wrapMediaGroup(updates: List<Update>): MessageWrapper {
			val messages = updates.map { it.message }.sortedBy { it.messageId }
			val first = messages.first()

			val author = first.from.userName ?: listOfNotNull(
				first.from.firstName, first.from.lastName
			).joinToString("_")
			val text = messages.firstNotNullOfOrNull { it.text ?: it.caption } ?: ""
			val reference = first.replyToMessage?.text ?: first.replyToMessage?.caption
			val fileWrappers = messages.mapNotNull { it.wrapFile() }

			return MessageWrapper(
				author,
				text,
				reference,
				"${first.messageId}",
				fileWrappers
			)
		}

		val chatId = key.substringBefore(':').toLong()
		val globalData = dataService.loadGlobalData()
		val discordChannelId = globalData.globalBus.find {
			it.telegramChatId == chatId
		}?.discordChannelId ?: return@MediaGroupCollector
		val discordChannel = ApiHolder.discord.getMessageChannelById(discordChannelId) ?: return@MediaGroupCollector
		val guildData = dataService.loadGuildData(discordChannel.guild)

		val messageWrapper = wrapMediaGroup(updates)

		send(messageWrapper, chatId, discordChannelId, guildData)
	}

	override fun receive(update: Update): MessageWrapper? {
		if (update.message.mediaGroupId != null) {
			collector.offer("${update.message.chatId}:${update.message.mediaGroupId}", update)
			return null
		}

		val fileWrappers = listOf(update.message.wrapFile())
		val messageWrapper = update.message.wrap(fileWrappers)
		return messageWrapper
	}

	override fun send(m: MessageWrapper, selfId: Long, destId: Long, guildData: GuildData) {
		val discordChannel = ApiHolder.discord.getMessageChannelById(destId) ?: return

		val fileWrappers = m.getFileWrappers().filter { it.fileType != FileType.SKIPPED }
		if (fileWrappers.isEmpty()) {
			val parts = m.asMessage().split(1999)
			if (!m.isCaption()) {
				parts.forEachIndexed { index, part ->
					discordChannel.sendMessage(part).apply {
						if (index == 0) {
							m.getReplyId()?.let { setMessageReference(it) }
						}
						queue()
					}
				}
			}
		} else {
			val parts = m.asMessage().split(1999)
			if (!m.isCaption()) {
				parts.dropLast(1).forEachIndexed { index, part ->
					discordChannel.sendMessage(part).apply {
						if (index == 0) {
							m.getReplyId()?.let { setMessageReference(it) }
						}
						queue()
					}
				}
			}

			val lastPart = parts.lastOrNull()

			fileWrappers.chunked(10).forEachIndexed { index, batch ->
				val allocs = batch.map {
					val filePath = it.allocateWithPath()
					val file = fileDao.getFile(filePath)
					val fileName = if (it.isSpoiler == true) "SPOILER_${file.name}" else file.name
					AllocatedFile(it, filePath, FileUpload.fromData(file, fileName))
				}

				val content = if (index == 0 && !m.isCaption()) (lastPart ?: m.asCaption()) else m.asCaption()

				discordChannel.sendFiles(allocs.map { it.uploadSupplier }).apply {
					setContent(content)
					if (index == 0 && parts.size == 1) {
						m.getReplyId()?.let { setMessageReference(it) }
					}
					queue { allocs.forEach { it.fileWrapper.freeByPath(it.filePath) } }
				}
			}
		}

		val hasSkippedFileWrappers = m.getFileWrappers().any { it.fileType == FileType.SKIPPED }
		if (hasSkippedFileWrappers) {
			ApiHolder.telegram.execute(SendMessage.builder().apply {
				chatId(selfId)
				text(I18n.of("file_limit", guildData).s())
			}.build())

			discordChannel.sendMessage(m.asCaption() + "\n\n" + I18n.of("file_limit", guildData)).queue()
		}
	}

	private fun Message.wrap(fileWrappers: List<FileWrapper?>): MessageWrapper = MessageWrapper(
		from.userName ?: listOfNotNull(from.firstName, from.lastName).joinToString("_"),
		text ?: caption ?: "",
		replyToMessage?.text ?: replyToMessage?.caption,
		"$messageId",
		fileWrappers.filterNotNull()
	)

	private fun Message.wrapFile(): FileWrapper? {
		fun openLimitedStream(fileId: String, size: Long): InputStream? =
			size.takeIf { it <= 19_999_999 }?.let {
				runCatching {
					val url = ApiHolder.telegram.execute(GetFile(fileId)).getFileUrl(config.telegramToken)
					URI(url).toURL().openStream()
				}.getOrNull()
			}

		fun nullOrSkipped(size: Long): FileWrapper? {
			if (size > 19_999_999) {
				return FileWrapper(ByteArray(0).inputStream(), null, FileType.SKIPPED, false)
			}
			return null
		}

		return when {
			photo != null -> {
				val size = photo.last().fileSize.toLong()
				openLimitedStream(photo.last().fileId, size)?.let {
					FileWrapper(it, "jpg", FileType.PHOTO, hasMediaSpoiler)
				} ?: nullOrSkipped(size)
			}

			video != null -> {
				val size = video.fileSize
				openLimitedStream(video.fileId, size)?.let {
					FileWrapper(it, "mp4", FileType.VIDEO, hasMediaSpoiler)
				} ?: nullOrSkipped(size)
			}

			audio != null -> {
				val size = audio.fileSize
				openLimitedStream(audio.fileId, size)?.let {
					FileWrapper(it, "mp3", FileType.AUDIO, hasMediaSpoiler)
				} ?: nullOrSkipped(size)
			}

			voice != null -> {
				val size = voice.fileSize
				openLimitedStream(voice.fileId, size)?.let {
					FileWrapper(it, "ogg", FileType.VOICE, hasMediaSpoiler)
				} ?: nullOrSkipped(size)
			}

			animation != null -> {
				val size = animation.fileSize
				openLimitedStream(animation.fileId, size)?.let {
					FileWrapper(it, "mp4", FileType.GIF, hasMediaSpoiler)
				} ?: nullOrSkipped(size)
			}

			document != null -> {
				val size = document.fileSize
				openLimitedStream(document.fileId, size)?.let {
					FileWrapper(it, document.fileName.ext(), FileType.DOC, hasMediaSpoiler)
				} ?: nullOrSkipped(size)
			}

			else -> null
		}
	}

	private fun String.ext(): String? {
		val i = lastIndexOf('.')

		return if (i != -1 && i < length - 1) substring(i + 1) else null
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
		val fileWrapper: FileWrapper, val filePath: String, val uploadSupplier: FileUpload
	)
}