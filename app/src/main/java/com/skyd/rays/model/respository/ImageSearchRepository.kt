package com.skyd.rays.model.respository

import android.graphics.Bitmap
import android.net.Uri
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.imageembedder.ImageEmbedder
import com.skyd.rays.appContext
import com.skyd.rays.base.BaseRepository
import com.skyd.rays.ext.toBitmap
import com.skyd.rays.model.db.dao.sticker.StickerDao
import com.skyd.rays.model.db.objectbox.entity.StickerEmbedding
import com.skyd.rays.model.db.objectbox.entity.StickerEmbedding_
import com.skyd.rays.util.stickerUuidToUri
import io.objectbox.BoxStore
import io.objectbox.kotlin.boxFor
import io.objectbox.kotlin.inValues
import io.objectbox.query.QueryBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map

class ImageSearchRepository(
    private val stickerDao: StickerDao,
    private val boxStore: BoxStore,
) : BaseRepository() {
    private val imageEmbedder by lazy {
        val baseOptions = BaseOptions.builder()
            .setDelegate(Delegate.CPU)
            .setModelAssetPath("mobilenet_v3_small.tflite")
            .build()
        val options = ImageEmbedder.ImageEmbedderOptions.builder()
            .setBaseOptions(baseOptions)
            .build()
        ImageEmbedder.createFromOptions(appContext, options)
    }

    private val nearestNeighborsResultFlow = MutableStateFlow<Map<String, Double>>(emptyMap())
    val stickerWithTagsResultList = nearestNeighborsResultFlow.flatMapLatest { uuids ->
        if (uuids.isEmpty()) {
            return@flatMapLatest flowOf()
        } else {
            stickerDao.getAllStickerWithTagsList(uuids.keys).map { list ->
                list.sortedBy { uuids[it.sticker.uuid] }
            }
        }
    }

    fun imageSearch(
        base: Uri,
        baseUuid: String? = null,
        maxResultCount: Int,
        distance: Double = 500.0,
    ): Flow<Unit> = flow {
        val nearestNeighborsResult = nearestNeighbors(base.toBitmap(), maxResultCount, distance)
        if (baseUuid != null) {
            nearestNeighborsResult.remove(baseUuid)
        }
        nearestNeighborsResultFlow.emit(nearestNeighborsResult)
        emit(Unit)
    }.flowOn(Dispatchers.IO)

    private suspend fun nearestNeighbors(
        base: Bitmap,
        maxResultCount: Int,
        distance: Double = 500.0,
    ): MutableMap<String, Double> {
        val result = mutableMapOf<String, Double>()
        preprocessingEmbedding()
        imageEmbedder.let { imageEmbedder ->
            val baseMpImage = BitmapImageBuilder(base).build()
            val baseEmbedding = imageEmbedder.embed(baseMpImage).embeddingResult()
                .embeddings()[0].floatEmbedding()
            val stickerEmbeddingBox = boxStore.boxFor(StickerEmbedding::class)
            val query = stickerEmbeddingBox
                .query(StickerEmbedding_.embedding.nearestNeighbors(baseEmbedding, maxResultCount))
                .build()
            result.putAll(query.findWithScores().filter { it.score <= distance }
                .associate { it.get().uuid to it.score })
        }
        return result
    }

    suspend fun preprocessingEmbedding() = imageEmbedder.let { imageEmbedder ->
        val allStickers = stickerDao.getAllStickerUuidList()
        val stickerEmbeddingBox = boxStore.boxFor(StickerEmbedding::class)
        val cachedEmbeddings = stickerEmbeddingBox.query()
            .inValues(
                StickerEmbedding_.uuid,
                allStickers.toTypedArray(),
                QueryBuilder.StringOrder.CASE_SENSITIVE
            )
            .build()
            .find()
            .map { it.uuid }
            .toSet()
        val unCachedEmbeddings = allStickers.subtract(cachedEmbeddings)
        stickerEmbeddingBox.put(
            unCachedEmbeddings.map { unCachedUuid ->
                val image = BitmapImageBuilder(appContext, stickerUuidToUri(unCachedUuid)).build()
                StickerEmbedding(
                    uuid = unCachedUuid,
                    embedding = imageEmbedder.embed(image).embeddingResult()
                        .embeddings()[0].floatEmbedding()
                )
            }
        )
    }
}