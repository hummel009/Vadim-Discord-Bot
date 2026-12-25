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
import net.dv8tion.jda.api.utils.FileUpload
import org.telegram.telegrambots.meta.api.methods.GetFile
import org.telegram.telegrambots.meta.api.methods.send.SendMessage
import org.telegram.telegrambots.meta.api.objects.Update
import org.telegram.telegrambots.meta.api.objects.message.Message
import java.io.InputStream
import java.net.URI

class TelegramServiceImpl : TelegramService {
    private val fileDao: FileDao = DaoFactory.fileDao

    private val collector = MediaGroupCollector()

    sealed class MaybeFileWrapper {
        data class Success(val wrapper: FileWrapper) : MaybeFileWrapper()
        object NoFile : MaybeFileWrapper()
        object FileLimit : MaybeFileWrapper()
    }

    private fun FileWrapper.wrap() = MaybeFileWrapper.Success(this)

    private fun openLimitedStream(fileId: String, size: Long): InputStream? =
        size.takeIf { it <= 20_971_519 }?.let {
            runCatching {
                val url = ApiHolder.telegram.execute(GetFile(fileId)).getFileUrl(config.telegramToken)
                URI(url).toURL().openStream()
            }.getOrNull()
        }

    private fun Message.wrapFile(): MaybeFileWrapper = when {
        photo != null -> openLimitedStream(
            photo.last().fileId, photo.last().fileSize.toLong()
        )?.let {
            FileWrapper(it, "jpg", FileType.PHOTO, hasMediaSpoiler).wrap()
        } ?: MaybeFileWrapper.FileLimit

        video != null -> openLimitedStream(video.fileId, video.fileSize)?.let {
            FileWrapper(it, "mp4", FileType.VIDEO, hasMediaSpoiler).wrap()
        } ?: MaybeFileWrapper.FileLimit

        audio != null -> openLimitedStream(audio.fileId, audio.fileSize)?.let {
            FileWrapper(it, "mp3", FileType.AUDIO, hasMediaSpoiler).wrap()
        } ?: MaybeFileWrapper.FileLimit

        voice != null -> openLimitedStream(voice.fileId, voice.fileSize)?.let {
            FileWrapper(it, "ogg", FileType.VOICE, hasMediaSpoiler).wrap()
        } ?: MaybeFileWrapper.FileLimit

        animation != null -> openLimitedStream(animation.fileId, animation.fileSize)?.let {
            FileWrapper(it, "mp4", FileType.GIF, hasMediaSpoiler).wrap()
        } ?: MaybeFileWrapper.FileLimit

        document != null -> openLimitedStream(document.fileId, document.fileSize)?.let {
            FileWrapper(it, document.fileName.ext(), FileType.DOC, hasMediaSpoiler).wrap()
        } ?: MaybeFileWrapper.FileLimit

        else -> MaybeFileWrapper.NoFile
    }

    private fun Message.wrap(fileWrappers: List<FileWrapper?>): MessageWrapper = MessageWrapper(
        (from.userName ?: listOfNotNull(from.firstName, from.lastName).joinToString("_")),
        text ?: caption ?: "",
        replyToMessage?.text ?: replyToMessage?.caption,
        messageId.toString(),
        fileWrappers
    )

    override fun receive(update: Update, selfId: Long, otherId: Long, guildData: GuildData): MessageWrapper? {
        val message = update.message ?: return null
        val mediaGroupId = message.mediaGroupId ?: return message.wrap(
            when (val result = message.wrapFile()) {
                is MaybeFileWrapper.Success -> listOf(result.wrapper)
                is MaybeFileWrapper.FileLimit -> listOf(null)
                is MaybeFileWrapper.NoFile -> listOf()
            }
        )

        collector.offer("${message.chatId}:$mediaGroupId", update)
        return null
    }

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
                val allocated = batch.map { fw ->
                    val filePath = fw.allocateWithPath()
                    val file = fileDao.getFile(filePath)
                    val fileName = if (fw.isSpoiler == true) "SPOILER_${file.name}" else file.name
                    AllocatedFile(fw, filePath, FileUpload.fromData(file, fileName))
                }

                val content = if (batchIndex == 0) (lastPart ?: caption) else caption

                discordChannel.sendFiles(allocated.map { it.uploadSupplier }).apply {
                    setContent(content)
                    if (batchIndex == 0 && parts.size == 1) {
                        m.getReplyId()?.let { setMessageReference(it) }
                    }
                    queue { allocated.forEach { (val fw, val filePath) -> fw.freeWithPath(filePath) } }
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

        if (length <= threshold) return listOf(this)

        val parts = mutableListOf<String>()
        var remaining = this

        while (remaining.length > threshold) {
            val splitIndex = findSplitIndex(remaining, threshold)
            parts.add(remaining.take(splitIndex))
            remaining = remaining.substring(splitIndex).trimStart()
        }

        if (remaining.isNotEmpty()) parts.add(remaining)
        return parts
    }

    private data class AllocatedFile(
        val fw: FileWrapper,
        val filePath: String,
        val uploadSupplier: FileUpload
    )
}