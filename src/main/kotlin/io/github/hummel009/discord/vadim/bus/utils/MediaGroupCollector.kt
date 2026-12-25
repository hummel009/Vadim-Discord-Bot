package io.github.hummel009.discord.vadim.bus.utils

import org.telegram.telegrambots.meta.api.objects.Update
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

class MediaGroupCollector {
    private class Group {
        val updates = mutableListOf<Update>()
        val lastUpdate = AtomicLong(System.currentTimeMillis())
    }

    private val groups = ConcurrentHashMap<String, Group>()

    /** @return true, если это первый апдейт новой группы */
    fun offer(key: String, update: Update): Boolean {
        var isNew = false
        groups.compute(key) { _, existing ->
            if (existing == null) {
                isNew = true
                Group().apply { updates.add(update) }
            } else {
                existing.updates.add(update)
                existing.lastUpdate.set(System.currentTimeMillis())
                existing
            }
        }
        return isNew
    }
}