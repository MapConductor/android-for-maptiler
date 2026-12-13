package com.mapconductor.maptiler.raster

import com.mapconductor.core.raster.RasterLayerController
import com.mapconductor.core.raster.RasterLayerManager
import com.mapconductor.core.raster.RasterLayerManagerInterface
import com.mapconductor.core.raster.RasterLayerState
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.launch

/**
 * MapTiler 用のラスターレイヤコントローラ。
 *
 * 追加・更新・削除の差分計算はコア基底 [RasterLayerController] が担い、実際のスタイル操作は
 * [MapTilerRasterLayerOverlayRenderer] へ委譲する。
 */
class MapTilerRasterLayerController(
    rasterLayerManager: RasterLayerManagerInterface<MapTilerRasterLayerHandle> = RasterLayerManager(),
    override val renderer: MapTilerRasterLayerOverlayRenderer,
) : RasterLayerController<MapTilerRasterLayerHandle>(rasterLayerManager, renderer) {
    /**
     * [upsert] で載せたレイヤ（マーカータイル、`mountRasterLayer`）。
     *
     * 規則は登録元ごとに 1 組で、[add] は渡された一式で置き換える。アプリのレイヤだけで
     * 置き換えると upsert 側のレイヤのヘッダが消えるので、ここに覚えておいて毎回足す。
     * android-for-maplibre / ios-sdk と同じ。
     */
    private val upserted = ConcurrentHashMap<String, RasterLayerState>()

    /**
     * ヘッダはレイヤを足す**前に**登録する。あとからだと最初のタイル要求が
     * ヘッダ無しで飛び、認証が要るサーバでは初回だけ 401 になる。
     */
    override suspend fun add(data: List<RasterLayerState>) {
        applyHeaders(data)
        super.add(data)
    }

    override suspend fun update(state: RasterLayerState) {
        applyHeaders(appStates().map { if (it.id == state.id) state else it })
        super.update(state)
    }

    /**
     * 地図（ページ側の `map`）ができたか。[reapply] で立つ。
     *
     * それより前に足すと JS 側に `map` が無く、コマンドが
     * `ReferenceError: map is not defined` で捨てられる。しかも upsert は
     * レイヤが載るのを待つので、準備完了時の [reapply] にも間に合わず、
     * レイヤは二度と載らない（`mountRasterLayer` を地図の準備前に呼ぶと起きた）。
     * 準備前の upsert は [upserted] に覚えるだけにして、[reapply] で足す。
     * ios-sdk の `styleGate` と同じ考え方。
     */
    @Volatile
    private var mapReady = false

    override suspend fun upsert(state: RasterLayerState) {
        upserted[state.id] = state
        applyHeaders(appStates())
        if (!mapReady) return
        super.upsert(state)
    }

    private suspend fun upsertNow(state: RasterLayerState) = super.upsert(state)

    override suspend fun removeById(id: String) {
        super.removeById(id)
        upserted.remove(id)
        applyHeaders(appStates())
    }

    override suspend fun clear() {
        upserted.clear()
        MapTilerRasterHeaderInjector.remove(this)
        super.clear()
    }

    override fun destroy() {
        upserted.clear()
        MapTilerRasterHeaderInjector.remove(this)
        super.destroy()
    }

    /** いま載っているアプリ側（[add] で渡された）のレイヤ。 */
    private fun appStates(): List<RasterLayerState> =
        rasterLayerManager
            .allEntities()
            .map { it.state }
            .filter { !upserted.containsKey(it.id) }

    /** アプリ側の一式に upsert 側を足して登録する。 */
    private fun applyHeaders(app: List<RasterLayerState>) {
        val ids = app.mapTo(mutableSetOf()) { it.id }
        MapTilerRasterHeaderInjector.apply(app + upserted.values.filter { it.id !in ids }, this)
    }

    /**
     * 既知のラスターレイヤを再適用する（地図 `ready` 後の復元用）。
     */
    fun reapply() {
        mapReady = true
        renderer.reapply(rasterLayerManager.allEntities().map { it.layer })
        val pending = upserted.values.filter { !rasterLayerManager.hasEntity(it.id) }
        if (pending.isNotEmpty()) {
            renderer.coroutine.launch { pending.forEach { upsertNow(it) } }
        }
    }
}
