package com.github.dave08.kacheable.internal.storage

import com.github.dave08.kacheable.CacheConfig
import com.github.dave08.kacheable.CacheEntryRef
import com.github.dave08.kacheable.CacheNamingStrategy
import com.github.dave08.kacheable.CacheReadAttempt
import com.github.dave08.kacheable.CacheReturn
import com.github.dave08.kacheable.CacheStorage
import com.github.dave08.kacheable.EnumMemberCacheReturn
import com.github.dave08.kacheable.ExpiryType
import com.github.dave08.kacheable.IsMemberCacheReturn
import com.github.dave08.kacheable.Observer
import com.github.dave08.kacheable.internal.CacheResultPolicy
import com.github.dave08.kacheable.internal.StorageWrite
import com.github.dave08.kacheable.internal.batchReadStart
import com.github.dave08.kacheable.internal.storage.hash.HashMapStorageStrategy
import com.github.dave08.kacheable.internal.storage.string.StringStorageStrategy
import com.github.dave08.kacheable.internal.timedEvent
import com.github.dave08.kacheable.internal.writeSkipped
import com.github.dave08.kacheable.store.KacheableStore
import com.github.dave08.kacheable.store.StoreMutationScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Storage representation only: no loader, fallback, refresh, or coordination decisions. */
internal class SelectedEntryStorage<K, V>(
    requestedKeys: List<K>,
    firstEntry: CacheEntryRef<V>,
    private val entry: (K) -> CacheEntryRef<V>,
    private val store: KacheableStore,
    private val naming: CacheNamingStrategy,
    private val config: CacheConfig?,
) {
    private val namer = CacheEntryNamer(naming)
    private val requested = buildMap(requestedKeys.size) {
        requestedKeys.forEachIndexed { index, key ->
            put(key, resolve(if (index == 0) firstEntry else entry(key)))
        }
    }

    // Context reads may include arbitrary sibling keys. Keep only the initial selection.
    private fun resolved(key: K): ResolvedEntry<V> = requested[key] ?: resolve(entry(key))

    private fun resolve(entry: CacheEntryRef<V>): ResolvedEntry<V> {
        val ref = entry.entryRef
        if (ref.storage == CacheStorage.Set) {
            val member = setMembershipEntry(ref.name, ref.cacheArgs, naming)
            val address = StoreEntryName.Layered(member.membersKey, member.requiredMember)
            return ResolvedEntry(entry.returnView, address, "${address.key}:${address.entry}", member)
        }

        val name = namer.nameEntry(ref.name, ref.cacheArgs)
        val address = if (ref.storage == CacheStorage.String) StringStorageStrategy.storeEntryName(name)
            else HashMapStorageStrategy.storeEntryName(name)
        val identity = when (address) {
            is StoreEntryName.Flat -> address.key
            is StoreEntryName.Layered -> "${address.key}::${address.entry}"
        }
        return ResolvedEntry(entry.returnView, address, identity)
    }

    fun address(key: K): StoreEntryName = resolved(key).address
    fun identity(key: K): String = resolved(key).identity

    suspend fun read(keys: List<K>, attempt: CacheReadAttempt, observation: Observer): Map<K, CachedValue<V>> {
        if (keys.isEmpty()) return emptyMap()
        return observation.timedEvent(attempt.batchReadStart) { readSelected(keys, attempt) }
    }

    // Inlining this entire suspend function into timedEvent duplicates its state machine and prevents JIT compilation.
    private suspend fun readSelected(keys: List<K>, attempt: CacheReadAttempt): Map<K, CachedValue<V>> {
        val result = linkedMapOf<K, CachedValue<V>>()
        val entries = if (attempt == CacheReadAttempt.PartitionContext) {
            val siblingKeys = keys
            buildMap { siblingKeys.forEach { key -> getOrPut(key) { resolved(key) } } }
        } else {
            requested
        }
        fun address(key: K): StoreEntryName = entries.getValue(key).address
        fun membership(key: K): SetMembershipEntry = checkNotNull(entries.getValue(key).membership)
        when (val view = entries.getValue(keys.first()).view) {
            is IsMemberCacheReturn -> {
                for ((_, group) in keys.groupBy { membership(it).membersKey }) {
                    val spec = membership(group.first())
                    val members = group.map { membership(it).requiredMember }.distinct()
                    val positive = store.areSetMembers(spec.membersKey, members)
                    val negative = if (view.cacheFalse) store.areSetMembers(spec.nonMembersKey, members.filterNot(positive::contains)) else emptySet()
                    for (key in group) {
                        val member = membership(key).requiredMember
                        val value = when (member) { in positive -> true; in negative -> false; else -> continue }
                        @Suppress("UNCHECKED_CAST")
                        result[key] = CachedValue(value as V)
                    }
                    touch(spec.membersKey, positive.isNotEmpty())
                    touch(spec.nonMembersKey, negative.isNotEmpty())
                }
            }
            is EnumMemberCacheReturn<*> -> {
                for ((_, group) in keys.groupBy { membership(it).membersKey }) {
                    val spec = membership(group.first())
                    for ((index, value) in view.values.withIndex()) {
                        val unresolved = group.filterNot(result::containsKey)
                        if (unresolved.isEmpty()) break
                        val classifiedKey = spec.classifiedKey(view.valueNames[index])
                        val present = store.areSetMembers(classifiedKey, unresolved.map { membership(it).requiredMember }.distinct())
                        for (key in unresolved) if (membership(key).requiredMember in present) {
                            @Suppress("UNCHECKED_CAST")
                            result[key] = CachedValue(value as V)
                        }
                        touch(classifiedKey, present.isNotEmpty())
                    }
                }
            }
            else -> {
                val flat = keys.filter { address(it) is StoreEntryName.Flat }
                if (flat.isNotEmpty()) {
                    val names = flat.map { (address(it) as StoreEntryName.Flat).key }.distinct()
                    val raw = if (config?.expiryType == ExpiryType.after_access)
                        store.getValuesRefreshingExpire(names, config.expiry) else store.getValues(names)
                    for (key in flat) raw[(address(key) as StoreEntryName.Flat).key]?.let {
                        result[key] = CachedValue(CacheResultPolicy.decodeCachedResult(it, config, entries.getValue(key).view.codec))
                    }
                }
                val layered = keys.filter { address(it) is StoreEntryName.Layered }
                for ((hash, group) in layered.groupBy { (address(it) as StoreEntryName.Layered).key }) {
                    val fields = group.map { (address(it) as StoreEntryName.Layered).entry }.distinct()
                    val raw = store.getHashValues(hash, fields)
                    for (key in group) raw[(address(key) as StoreEntryName.Layered).entry]?.let {
                        result[key] = CachedValue(CacheResultPolicy.decodeCachedResult(it, config, entries.getValue(key).view.codec))
                    }
                    touch(hash, raw.isNotEmpty())
                }
            }
        }
        return result
    }

    private suspend fun touch(key: String, present: Boolean) {
        if (present && config?.expiryType == ExpiryType.after_access) store.setExpire(key, config.expiry)
    }

    /** Plans every value before submitting the existing grouped mutation operation. */
    suspend fun publish(values: Map<K, V>, predicate: (V) -> Boolean, observation: Observer) {
        val writes = mutableListOf<suspend StoreMutationScope.() -> Unit>()
        val touched = linkedSetOf<String>()
        for ((key, value) in values) {
            val selected = resolved(key)
            val view = selected.view
            val write: (suspend StoreMutationScope.() -> Unit)? = when (view) {
                is IsMemberCacheReturn -> {
                    val boolean = value as Boolean
                    if (!shouldWriteSetMembershipResult(boolean, view.cacheFalse) { predicate(value) }) null
                    else {
                        val spec = checkNotNull(selected.membership)
                        touched += spec.keyFor(boolean)
                        mutation {
                            deleteSetMember(spec.membersKey, spec.requiredMember)
                            if (view.cacheFalse) deleteSetMember(spec.nonMembersKey, spec.requiredMember)
                            addSetMember(spec.keyFor(boolean), spec.requiredMember)
                        }
                    }
                }
                is EnumMemberCacheReturn<*> -> {
                    if (!predicate(value)) null else {
                        val spec = checkNotNull(selected.membership)
                        val index = view.values.indexOfFirst { it == value }
                        require(index >= 0) { "Classification value is not a configured enum member." }
                        val target = spec.classifiedKey(view.valueNames[index])
                        touched += target
                        mutation {
                            view.valueNames.forEach { deleteSetMember(spec.classifiedKey(it), spec.requiredMember) }
                            addSetMember(target, spec.requiredMember)
                        }
                    }
                }
                else -> {
                    val raw = CacheResultPolicy.encodeResultToSave(value, config, predicate, view.codec)
                    if (raw == null) null else {
                        val address = selected.address
                        touched += when (address) { is StoreEntryName.Flat -> address.key; is StoreEntryName.Layered -> address.key }
                        mutation { set(address, raw) }
                    }
                }
            }
            if (write != null) writes += write
            else observation.event(writeSkipped)
        }
        if (writes.isEmpty()) return
        observation.timedEvent(StorageWrite) {
            currentCoroutineContext().ensureActive()
            store.mutate {
                writes.forEach { it() }
                if (config != null && config.expiryType != ExpiryType.none) touched.forEach { setExpire(it, config.expiry) }
            }
        }
    }
}

private class ResolvedEntry<V>(
    val view: CacheReturn<V, *>,
    val address: StoreEntryName,
    val identity: String,
    val membership: SetMembershipEntry? = null,
)

private fun mutation(block: suspend StoreMutationScope.() -> Unit): suspend StoreMutationScope.() -> Unit = block
