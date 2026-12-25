package io.github.hummel009.discord.vadim.bus.utils

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.telegram.telegrambots.meta.api.objects.Update
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.microseconds

class MediaGroupCollector(
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.IO),
    private val collectingTime: Duration = 1000.microseconds
) {
    private class Group {
        val updates = mutableListOf<Update>()
        val future = CompletableFuture<List<Update>>()
    }

    private val updatesGroups = ConcurrentHashMap<String, Group>()

    /**
     * Регистрирует апдейт в его media-группе.
     * @return future, который завершится полным списком апдейтов, ЕСЛИ этот вызов
     *         создал группу (т.е. пришёл первым). Иначе null — апдейт добавлен к
     *         уже собирающейся группе, обрабатывать его отдельно не нужно.
     */
    fun register(key: String, update: Update): CompletableFuture<List<Update>>? {
        synchronized(updatesGroups) {
            if (updatesGroups[key] != null) {
                updatesGroups[key]?.updates?.add(update)
                return null
            } else {
                updatesGroups[key] = Group().apply { updates.add(update) }

                scope.launch {
                    delay(collectingTime)
                    val completed = synchronized(updatesGroups) { updatesGroups.remove(key) } ?: return@launch
                    val sorted = completed.updates.sortedBy { it.message?.messageId ?: Int.MAX_VALUE }
                    completed.future.complete(sorted)
                }

                return updatesGroups[key]?.future
            }
        }
    }
}