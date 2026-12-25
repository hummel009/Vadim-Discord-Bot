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
import io.github.hummel009.discord.vadim.utils.I18n
import io.github.hummel009.discord.vadim.utils.config
import io.github.hummel009.discord.vadim.utils.getMessageChannelById
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import net.dv8tion.jda.api.utils.FileUpload
import org.telegram.telegrambots.meta.api.methods.GetFile
import org.telegram.telegrambots.meta.api.methods.send.SendMessage
import org.telegram.telegrambots.meta.api.objects.Update
import org.telegram.telegrambots.meta.api.objects.message.Message
import java.net.URI
import java.util.concurrent.TimeUnit

class TelegramServiceImpl(private val scope: CoroutineScope = CoroutineScope(Dispatchers.Default)) : TelegramService {
	private val fileDao: FileDao = DaoFactory.fileDao

	override fun receive(update: Update): MessageWrapper? {
        val message = update.message
            ?: return null
        val mediaGroupId = message.mediaGroupId
            ?: return message.wrap(listOf(message.extractFileWrapper()))
        val collector = MediaGroupCollector(scope)

        val key = "${message.chatId}:$mediaGroupId"
        val future = collector.register(key, update)
            ?: return null

        return try {
            val albumUpdates = future.get(2, TimeUnit.SECONDS)
            buildAlbumWrapper(albumUpdates)
        } catch (e: Exception) {
            null
        }
	}

    private fun buildAlbumWrapper(updates: List<Update>): MessageWrapper? {
        val sorted = updates.sortedBy { it.message?.messageId ?: Int.MAX_VALUE }
        val firstMessage = sorted.firstOrNull()?.message ?: return null
        return firstMessage.wrap(sorted.map { it.message.extractFileWrapper() })
    }

    private fun makeFileWrapper(fileId: String, fileSize: Long, ext: String?, type: FileType, hasSpoiler: Boolean): FileWrapper? {
        val stream = fileSize.takeIf { it <= 19_999_999 }?.let {
            runCatching {
                val url = ApiHolder.telegram.execute(GetFile(fileId)).getFileUrl(config.telegramToken)
                URI(url).toURL().openStream()
            }.getOrNull()
        }
        return stream?.let {
            FileWrapper(it, ext, type, hasSpoiler)
        }
    }

    private fun Message.extractFileWrapper(): FileWrapper? {
        val spoiler = hasMediaSpoiler
        return when {
            photo != null -> photo.lastOrNull()?.let {
                makeFileWrapper(it.fileId, it.fileSize.toLong(), "jpg", FileType.PHOTO, spoiler)
            }
            video != null -> video.let {
                makeFileWrapper(it.fileId, it.fileSize, "mp4", FileType.VIDEO, spoiler)
            }
            audio != null -> audio.let {
                makeFileWrapper(it.fileId, it.fileSize, "mp3", FileType.AUDIO, spoiler)
            }
            voice != null -> voice.let {
                makeFileWrapper(it.fileId, it.fileSize, "ogg", FileType.VOICE, spoiler)
            }
            animation != null -> animation.let {
                // Telegram stores gifs in mp4 format
                makeFileWrapper(it.fileId, it.fileSize, "mp4", FileType.GIF, spoiler)
            }
            document != null -> document.let {
                makeFileWrapper(it.fileId, it.fileSize, it.fileName.ext(), FileType.DOC, spoiler)
            }
            else -> null
        }
    }
    private fun Message.wrap(fileWrappers: List<FileWrapper?>): MessageWrapper =
        MessageWrapper(
            (this.from.userName ?: listOfNotNull(
                this.from.firstName, this.from.lastName
            ).joinToString("_")),
            this.text ?: this.caption ?: "",
            this.replyToMessage?.text ?: this.replyToMessage?.caption,
            this.messageId.toString(),
            fileWrappers
        )

    override fun send(m: MessageWrapper, selfId: Long, otherId: Long, guildData: GuildData) {
        val discordChannel = ApiHolder.discord.getMessageChannelById(otherId) ?: return

        val fileWrappers = m.getFileWrappers()
        val validFiles = fileWrappers.filter { it.fileType != FileType.NULL }
        val nullFiles = fileWrappers.filter { it.fileType == FileType.NULL }

        val text = if (m.isCaption()) m.asCaption() else m.asMessage(true)
        val parts = text.split(1999)

        parts.dropLast(1).forEachIndexed { index, part ->
            discordChannel.sendMessage(part).apply {
                if (index == 0) {
                    m.getReplyId()?.let { setMessageReference(it) }
                }
                queue()
            }
        }

        val lastPart = parts.lastOrNull()
        if (validFiles.isEmpty()) {
            lastPart?.let { part ->
                discordChannel.sendMessage(part).apply {
                    if (parts.size == 1) {
                        m.getReplyId()?.let { setMessageReference(it) }
                    }
                    queue()
                }
            }
        } else {
            val caption = m.asCaption()

            validFiles.chunked(10).forEachIndexed { batchIndex, batch ->
                val entries = batch.map { fw ->
                    val filePath = fw.allocateWithPath()
                    val file = fileDao.getFile(filePath)
                    val fileName = if (fw.isSpoiler == true) "SPOILER_${file.name}" else file.name
                    FileEntry(fw, filePath, FileUpload.fromData(file, fileName))
                }

                val content = if (batchIndex == 0) (lastPart ?: caption) else caption

                discordChannel.sendFiles(entries.map { it.upload }).apply {
                    setContent(content)
                    // Reply на batch 0, только если никаких text-only сообщений до него не было
                    if (batchIndex == 0 && parts.size == 1) {
                        m.getReplyId()?.let { setMessageReference(it) }
                    }
                    queue { entries.forEach { it.fw.freeWithPath(it.filePath) } }
                }
            }
        }

        if (nullFiles.isNotEmpty()) {
            ApiHolder.telegram.execute(SendMessage.builder().apply {
                chatId(selfId)
                text(I18n.of("file_limit", guildData).s())
            }.build())

            discordChannel.sendMessage(m.asCaption() + "\n\n" + I18n.of("file_limit", guildData)).queue()
        }
    }

    private data class FileEntry(
        val fw: FileWrapper,
        val filePath: String,
        val upload: FileUpload
    )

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
}