package org.modelix.model.client2

import org.modelix.datastructures.objects.IObjectData
import org.modelix.datastructures.objects.IObjectDeserializer
import org.modelix.datastructures.objects.IObjectGraph
import org.modelix.datastructures.objects.Object
import org.modelix.datastructures.objects.ObjectHash
import org.modelix.datastructures.objects.ObjectReference
import org.modelix.datastructures.objects.ObjectReferenceImpl
import org.modelix.datastructures.objects.getHashString
import org.modelix.datastructures.objects.upcast
import org.modelix.incremental.SLRUMap
import org.modelix.kotlin.utils.AtomicLong
import org.modelix.kotlin.utils.JvmSynchronized
import org.modelix.kotlin.utils.WeakValueMap
import org.modelix.kotlin.utils.getOrPut
import org.modelix.kotlin.utils.runBlockingIfJvm
import org.modelix.model.lazy.MissingEntryException
import org.modelix.model.lazy.RepositoryId
import org.modelix.model.persistent.CPVersion
import org.modelix.streams.BulkRequestStreamExecutor
import org.modelix.streams.IBulkExecutor
import org.modelix.streams.IStream
import org.modelix.streams.IStreamExecutor
import org.modelix.streams.SimpleStreamExecutor

data class ModelClientGraphConfig(
    val lazyLoadingEnabled: Boolean = false,
    val blockingQueriesAllowed: Boolean = false,
)

/**
 * Versions received via [IModelClientV2.pull] are fully loaded. History is loaded on demand.
 */
class ModelClientGraph(
    val client: IModelClientV2Internal,
    val repositoryId: RepositoryId,
    var config: ModelClientGraphConfig = ModelClientGraphConfig(),
) : IObjectGraph {
    companion object {
        val instanceIdSequence = AtomicLong(0L)
    }

    private val instanceId = instanceIdSequence.incrementAndGet()
    private val dataDedupeCache = WeakValueMap<ObjectHash, IObjectData>()

    private var eagerLoadingObjects: Map<ObjectHash, String>? = null
    private val streamExecutor = BulkRequestStreamExecutor(object : IBulkExecutor<String, String> {
        override fun execute(keys: List<String>): Map<String, String> {
            if (config.blockingQueriesAllowed) {
                return runBlockingIfJvm {
                    client.getObjects(repositoryId, keys.asSequence())
                }
            } else {
                throw UnsupportedOperationException("Use suspendable queries")
            }
        }
        override suspend fun executeSuspending(keys: List<String>): Map<String, String> {
            return client.getObjects(repositoryId, keys.asSequence())
        }
    })

    /**
     * Lazy loading shouldn't be used extensively without stream based bulk requests, but in case it is, let's have a
     * tiny cache to avoid turning a bad performance into a terrible one.
     */
    private var lazyLoadingCache = object : SLRUMap<ObjectHash, String>(1000, 1000) {
        override fun evicted(key: ObjectHash, value: String) {}
    }

    override fun toString(): String {
        return "ModelClientGraph[clientId=${client.getClientId()}, repositoryId=$repositoryId, instanceId=$instanceId]"
    }

    @JvmSynchronized
    fun loadVersion(
        rootHash: ObjectHash,
        receivedObjects: Map<ObjectHash, String>,
    ): Object<CPVersion> {
        check(eagerLoadingObjects == null) { "Object loading already in progress" }
        eagerLoadingObjects = receivedObjects
        try {
            val loadedVersion = (
                eagerLoadObjects(ObjectReferenceImpl(this, rootHash, CPVersion))
                    ?: throw MissingEntryException(rootHash.toString())
                )
            return withUnloadedHistory(loadedVersion)
        } finally {
            eagerLoadingObjects = null
        }
    }

    fun withUnloadedHistory(version: Object<CPVersion>): Object<CPVersion> {
        val withoutHistory = version.data.withUnloadedHistory()
        dataDedupeCache.put(version.getHash(), withoutHistory)
        return Object(withoutHistory, ObjectReferenceImpl(this, version.getHash(), withoutHistory))
    }

    private fun <T : IObjectData> eagerLoadObjects(
        ref: ObjectReference<T>,
    ): Object<T>? {
        ref.getObjectIfLoaded()?.let { return it }
        val serialized = eagerLoadingObjects?.get(ref.getHash())
        if (serialized == null) {
            return findData(ref)?.let { Object(it, ref) }
        }
        val deserialized: T = dataDedupeCache.getOrPut(ref.getHash()) {
            ref.getDeserializer().deserialize(serialized, this)
        }.upcast()
        ref.upcast<T>().load(deserialized)

        // recursively load other objects
        for (otherRef in deserialized.getAllReferences()) {
            eagerLoadObjects(otherRef)
        }

        return Object(deserialized, ref)
    }

    @JvmSynchronized
    override fun <T : IObjectData> fromHash(
        hash: ObjectHash,
        deserializer: IObjectDeserializer<T>,
    ): ObjectReference<T> {
        return if (deserializer == CPVersion && eagerLoadingObjects?.contains(hash) != true) {
            // References to versions always start as unloaded to allow garbage collection of old versions.
            // Except when they were included in the last response from the server. We only want to get rid of old
            // objects that are already in memory, but new ones were sent for a reason.
            ObjectReferenceImpl(this, hash, deserializer)
        } else {
            dataDedupeCache.get(hash)?.let { ObjectReferenceImpl(this, hash, it.upcast<T>()) }
                ?: ObjectReferenceImpl(this, hash, deserializer)
        }
    }

    @JvmSynchronized
    override fun <T : IObjectData> fromDeserialized(
        hash: ObjectHash,
        data: T,
    ): ObjectReference<T> {
        if (config.lazyLoadingEnabled) {
            return ObjectReferenceImpl(this, hash, data)
        } else {
            // Should never be called, because all deserialization happens internally.
            throw UnsupportedOperationException()
        }
    }

    @JvmSynchronized
    override fun <T : IObjectData> fromCreated(data: T): ObjectReference<T> {
        // Caching happens later in [write].
        // This reference state exists to avoid hash computations so we shouldn't add it to the cache yet.
        return ObjectReferenceImpl(this, data)
    }

    override fun getStreamExecutor(): IStreamExecutor {
        return if (config.lazyLoadingEnabled) streamExecutor else SimpleStreamExecutor
    }

    private fun <T : IObjectData> findData(ref: ObjectReference<T>): T? {
        return ref.getLoadedData()
            ?: dataDedupeCache.get(ref.getHash())?.upcast<T>()?.also { ref.upcast<T>().load(it) }
            ?: eagerLoadingObjects?.get(ref.getHash())?.let {
                loadFromSerialized(ref, it).data
            }?.upcast<T>()
            ?: lazyLoadingCache[ref.getHash()]?.let { loadFromSerialized(ref, it).data }
    }

    private fun <T : IObjectData> loadFromSerialized(ref: ObjectReference<T>, serialized: String): Object<T> {
        ref.getObjectIfLoaded()?.let { return it }
        val data = deserialize(serialized, ref.getHash(), ref.getDeserializer())
        ref.upcast<T>().load(data)
        return Object(data, ref)
    }

    private fun <T : IObjectData> deserialize(
        serialized: String,
        hash: ObjectHash,
        deserializer: IObjectDeserializer<T>,
    ): T {
        return dataDedupeCache.getOrPut(hash) { deserializer.deserialize(serialized, this) }.upcast()
    }

    @JvmSynchronized
    override fun <T : IObjectData> request(ref: ObjectReference<T>): IStream.One<T> {
        findData(ref)?.let { IStream.of(it) }?.let { return it }
        if (!config.lazyLoadingEnabled) throw LazyLoadingDisabledException(ref.getHashString())
        return streamExecutor.enqueue(ref.getHashString()).orNull().map { serialized ->
            if (serialized == null) throw MissingEntryException(ref.getHashString())
            lazyLoadingCache[ref.getHash()] = serialized
            loadFromSerialized(ref, serialized).data
        }
    }

    override fun <T : IObjectData> requestNow(ref: ObjectReference<T>): Object<T> {
        ref.getLoadedData()?.let { return Object(it, ref) }
        if (!config.lazyLoadingEnabled) throw LazyLoadingDisabledException(ref.getHashString())
        return Object(streamExecutor.query { request(ref) }, ref)
    }

    /**
     * Objects are expected to be stored in [IModelClientV2.push] using [Object.objectDiff]
     */
    override fun write(obj: Object<*>) {
        dataDedupeCache.put(obj.getHash(), obj.data)
    }
}

class LazyLoadingDisabledException(hash: String) : MissingEntryException(hash)
