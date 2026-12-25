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
import net.dv8tion.jda.api.events.message.MessageReceivedEvent
import org.telegram.telegrambots.meta.api.methods.ParseMode
import org.telegram.telegrambots.meta.api.methods.send.*
import org.telegram.telegrambots.meta.api.objects.InputFile
import org.telegram.telegrambots.meta.api.objects.ReplyParameters
import org.telegram.telegrambots.meta.api.objects.media.InputMedia
import org.telegram.telegrambots.meta.api.objects.media.InputMediaAnimation
import org.telegram.telegrambots.meta.api.objects.media.InputMediaAudio
import org.telegram.telegrambots.meta.api.objects.media.InputMediaDocument
import org.telegram.telegrambots.meta.api.objects.media.InputMediaPhoto
import org.telegram.telegrambots.meta.api.objects.media.InputMediaVideo
import java.io.File
import java.io.InputStream
import java.net.URI

class DiscordServiceImpl : DiscordService {
	private val fileDao: FileDao = DaoFactory.fileDao

	override fun receive(event: MessageReceivedEvent): MessageWrapper {
		val fileWrappers = mutableListOf<FileWrapper?>()

		fun openLimitedStream(url: String, size: Int): InputStream? =
			size.takeIf { it <= 9_999_999 }?.let {
				runCatching {
					URI(url).toURL().openStream()
				}.getOrNull()
			}

		for (attachment in event.message.attachments) {
			val fileExtension = attachment.fileExtension?.lowercase()

			when {
				listOf("png", "jpg", "jpeg", "webp", "svg", "tiff").any {
					fileExtension?.lowercase() == it
				} -> {
					val stream = openLimitedStream(attachment.url, attachment.size)
					val wrapper = stream?.let {
						FileWrapper(it, fileExtension, FileType.PHOTO, attachment.isSpoiler)
					}
					fileWrappers.add(wrapper)
				}

				listOf("mp4", "mpg", "mpeg", "webm", "mov", "avi").any {
					fileExtension?.lowercase() == it
				} -> {
					val stream = openLimitedStream(attachment.url, attachment.size)
					val wrapper = stream?.let {
						FileWrapper(it, fileExtension, FileType.VIDEO, attachment.isSpoiler)
					}
					fileWrappers.add(wrapper)
				}

				listOf("mp3").any {
					fileExtension?.lowercase() == it
				} -> {
					val stream = openLimitedStream(attachment.url, attachment.size)
					val wrapper = stream?.let {
						FileWrapper(it, fileExtension, FileType.AUDIO, attachment.isSpoiler)
					}
					fileWrappers.add(wrapper)
				}

				listOf("ogg").any {
					fileExtension?.lowercase() == it
				} -> {
					val stream = openLimitedStream(attachment.url, attachment.size)
					val wrapper = stream?.let {
						FileWrapper(it, fileExtension, FileType.VOICE, attachment.isSpoiler)
					}
					fileWrappers.add(wrapper)
				}

				listOf("gif").any {
					fileExtension?.lowercase() == it
				} -> {
					val stream = openLimitedStream(attachment.url, attachment.size)
					val wrapper = stream?.let {
						FileWrapper(it, fileExtension, FileType.GIF, attachment.isSpoiler)
					}
					fileWrappers.add(wrapper)
				}

				else -> {
					val stream = openLimitedStream(attachment.url, attachment.size)
					val wrapper = stream?.let {
						FileWrapper(it, fileExtension, FileType.DOC, attachment.isSpoiler)
					}
					fileWrappers.add(wrapper)
				}
			}
		}

		return MessageWrapper(
			event.message.author.effectiveName,
			event.message.contentStripped,
			event.message.referencedMessage?.contentStripped,
			event.message.id,
			fileWrappers
		)
	}

    override fun send(m: MessageWrapper, selfId: Long, otherId: Long, guildData: GuildData) {
        val discordChannel = ApiHolder.discord.getMessageChannelById(selfId) ?: return

        val fileWrappers = m.getFileWrappers()
        val validFiles = fileWrappers.filter { it.fileType != FileType.NULL }
        val nullFiles = fileWrappers.filter { it.fileType == FileType.NULL }

        val text = if (m.isCaption()) m.asCaption() else m.asMessage()
        var replyConsumed = false

        if (validFiles.isEmpty()) {
            val replyId = m.getReplyId()?.toInt()
            ApiHolder.telegram.execute(SendMessage.builder().apply {
                chatId(otherId)
                text(text)
                parseMode(ParseMode.MARKDOWNV2)
                replyParameters(ReplyParameters.builder().apply {
                    messageId(replyId)
                }.build())
            }.build())
        } else {
            // Если файлы есть, текст (или caption) станет caption'ом первого
            // батча. Если он длиннее 1024 (лимит caption в Telegram) — дорезаем,
            // а переполнение шлём text-only сообщениями ПЕРЕД альбомами.
            var captionForAlbum: String = text
            val overflowParts = mutableListOf<String>()

            if (captionForAlbum.length > 1024) {
                val sub = captionForAlbum.split(1024)
                overflowParts.addAll(sub.dropLast(1))
            }

            overflowParts.forEach { part ->
                val replyId = if (!replyConsumed) m.getReplyId()?.toInt() else null
                if (replyId != null) replyConsumed = true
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
                it.fileType == FileType.PHOTO || it.fileType == FileType.VIDEO ||
                        it.fileType == FileType.GIF || it.fileType == FileType.DOC
            }
            val audio = validFiles.filter { it.fileType == FileType.AUDIO }
            val voice = validFiles.filter { it.fileType == FileType.VOICE }

            var isFirstBatch = true

            fun sendBatch(batch: List<FileWrapper>) {
                val content = if (isFirstBatch) text else m.asCaption()
                val replyId = if (!replyConsumed) m.getReplyId()?.toInt() else null
                if (replyId != null) replyConsumed = true
                sendMediaBatch(batch, otherId, content, replyId)
                isFirstBatch = false
            }

            visual.chunked(10).forEach{ sendBatch(it) }
            audio.chunked(10).forEach{ sendBatch(it) }

            voice.forEach { fw ->
                val content = if (isFirstBatch) text else m.asCaption()
                val replyId = if (!replyConsumed) m.getReplyId()?.toInt() else null
                if (replyId != null) replyConsumed = true
                sendSingleFile(fw, otherId, content, replyId)
                isFirstBatch = false
            }
        }

        // NULL-файлы — одно уведомление, без дублирования caption'а на каждый файл.
        if (nullFiles.isNotEmpty()) {
            discordChannel.sendMessage(I18n.of("file_limit", guildData).s()).queue()
            ApiHolder.telegram.execute(SendMessage.builder().apply {
                chatId(otherId)
                text(m.asCaption() + "\n\n" + I18n.of("file_limit", guildData))
            }.build())
        }
    }

    private fun sendMediaBatch(files: List<FileWrapper>, chatId: Long, captionText: String, replyId: Int?) {
        if (files.size == 1) {
            sendSingleFile(files.first(), chatId, captionText, replyId)
            return
        }

        val allocated = files.map { it to it.allocateWithPath() }
        try {
            val media: List<InputMedia> = files.mapIndexed { index, fw ->
                val file = fileDao.getFile(allocated[index].second)
                // caption — строго только на первом элементе альбома
                val cap = if (index == 0) captionText else null
                buildInputMedia(fw, file, allocated[index].second, cap)
            }

            ApiHolder.telegram.execute(SendMediaGroup.builder().apply {
                chatId(chatId)
                media(media as InputMedia?)
                if (replyId != null) {
                    replyParameters(ReplyParameters.builder().apply {
                        messageId(replyId)
                    }.build())
                }
            }.build())
        } finally {
            allocated.forEach { [fw, path] -> fw.freeWithPath(path) }
        }
    }

    private fun buildInputMedia(
        fw: FileWrapper,
        file: File,
        attachName: String,
        captionText: String?
    ): InputMedia {
        val media = when (fw.fileType) {
            FileType.PHOTO -> InputMediaPhoto(file, attachName).also { it.hasSpoiler = fw.isSpoiler }
            FileType.VIDEO -> InputMediaVideo(file, attachName).also { it.hasSpoiler = fw.isSpoiler }
            FileType.GIF -> InputMediaAnimation(file, attachName).also { it.hasSpoiler = fw.isSpoiler }
            FileType.AUDIO -> InputMediaAudio(file, attachName)
            FileType.DOC -> InputMediaDocument(file, attachName)
            else -> throw IllegalArgumentException("Unsupported file type for album: ${fw.fileType}")
        }

        if (!captionText.isNullOrEmpty()) {
            media.caption = captionText
            media.parseMode = ParseMode.MARKDOWNV2
        }

        return media
    }

    private fun sendSingleFile(fw: FileWrapper, chatId: Long, captionText: String, replyId: Int?) {
        val filePath = fw.allocateWithPath()
        try {
            val input = InputFile(fileDao.getFile(filePath))
            val reply = replyId?.let { ReplyParameters.builder().messageId(it).build() }
            val hasCaption = captionText.isNotEmpty()

            when (fw.fileType) {
                FileType.PHOTO -> ApiHolder.telegram.execute(SendPhoto.builder()
                    .chatId(chatId).photo(input).hasSpoiler(fw.isSpoiler).apply {
                        if (hasCaption) { caption(captionText); parseMode(ParseMode.MARKDOWNV2) }
                        reply?.let { replyParameters(it) }
                    }.build())

                FileType.VIDEO -> ApiHolder.telegram.execute(SendVideo.builder()
                    .chatId(chatId).video(input).hasSpoiler(fw.isSpoiler).apply {
                        if (hasCaption) { caption(captionText); parseMode(ParseMode.MARKDOWNV2) }
                        reply?.let { replyParameters(it) }
                    }.build())

                FileType.AUDIO -> ApiHolder.telegram.execute(SendAudio.builder()
                    .chatId(chatId).audio(input).apply {
                        if (hasCaption) { caption(captionText); parseMode(ParseMode.MARKDOWNV2) }
                        reply?.let { replyParameters(it) }
                    }.build())

                FileType.VOICE -> ApiHolder.telegram.execute(SendVoice.builder()
                    .chatId(chatId).voice(input).apply {
                        if (hasCaption) { caption(captionText); parseMode(ParseMode.MARKDOWNV2) }
                        reply?.let { replyParameters(it) }
                    }.build())

                FileType.GIF -> ApiHolder.telegram.execute(SendAnimation.builder()
                    .chatId(chatId).animation(input).hasSpoiler(fw.isSpoiler).apply {
                        if (hasCaption) { caption(captionText); parseMode(ParseMode.MARKDOWNV2) }
                        reply?.let { replyParameters(it) }
                    }.build())

                FileType.DOC -> ApiHolder.telegram.execute(SendDocument.builder()
                    .chatId(chatId).document(input).apply {
                        if (hasCaption) { caption(captionText); parseMode(ParseMode.MARKDOWNV2) }
                        reply?.let { replyParameters(it) }
                    }.build())

                else -> throw IllegalArgumentException("Unsupported file type: ${fw.fileType}")
            }
        } finally {
            fw.freeWithPath(filePath)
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