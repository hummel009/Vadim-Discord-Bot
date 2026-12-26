package io.github.hummel009.discord.vadim.bus.utils

import org.telegram.telegrambots.meta.api.objects.Update
import java.util.concurrent.*

class MediaGroupCollector(
	private val flushDelayMs: Long = 1000,
	private val onFlush: (key: String, updates: List<Update>) -> Unit,
) {
	private class Group {
		val updates = mutableListOf<Update>()
		var scheduled: ScheduledFuture<*>? = null
	}

	private val groups: ConcurrentHashMap<String, Group> = ConcurrentHashMap()

	private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
		Thread(r, "media-group-collector").apply { isDaemon = true }
	}

	fun offer(key: String, update: Update): Boolean {
		var isNew = false
		groups.compute(key) { _, existing ->
			val group = existing ?: Group().also { isNew = true }
			group.updates.add(update)
			group.scheduled?.cancel(false)
			group.scheduled = scheduler.schedule({
				val removed = groups.remove(key)
				if (removed != null) {
					val batch = synchronized(removed) { removed.updates.toList() }
					if (batch.isNotEmpty()) {
						onFlush(key, batch)
					}
				}
			}, flushDelayMs, TimeUnit.MILLISECONDS)
			group
		}
		return isNew
	}
}