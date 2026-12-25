package io.github.hummel009.discord.vadim.bus.utils

import org.telegram.telegrambots.meta.api.objects.Update
import java.util.concurrent.*
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

class MediaGroupCollector(
	private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor {
		Thread(it, "media-group-collector").apply { isDaemon = true }
	}, private val collectingTime: Duration = 1000.milliseconds
) {
	private class Group {
		val updates = mutableListOf<Update>()
		val future = CompletableFuture<List<Update>>()
	}

	private val updatesGroups: ConcurrentHashMap<String, Group> = ConcurrentHashMap()

	fun register(key: String, update: Update): CompletableFuture<List<Update>>? {
		val created = Group().apply { updates.add(update) }

		val result = updatesGroups.compute(key) { _, existing ->
			if (existing == null) {
				created
			} else {
				existing.updates.add(update)
				existing
			}
		}

		if (result !== created) {
			return null
		}

		scheduler.schedule(
			{ finish(key) }, collectingTime.inWholeNanoseconds, TimeUnit.NANOSECONDS
		)

		return created.future
	}

	private fun finish(key: String) {
		val group = updatesGroups.remove(key) ?: return
		val sorted = group.updates.sortedBy { it.message?.messageId ?: Int.MAX_VALUE }
		group.future.complete(sorted)
	}
}