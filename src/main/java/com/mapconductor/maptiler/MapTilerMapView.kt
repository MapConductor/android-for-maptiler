package com.mapconductor.maptiler

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.IntSize
import com.mapconductor.compose.CollectAndRenderOverlays
import com.mapconductor.compose.MapViewScope
import com.mapconductor.compose.circle.LocalCircleCollector
import com.mapconductor.compose.groundimage.LocalGroundImageCollector
import com.mapconductor.compose.info.LocalInfoBubbleCollector
import com.mapconductor.compose.marker.LocalMarkerCollector
import com.mapconductor.compose.polygon.LocalPolygonCollector
import com.mapconductor.compose.polyline.LocalPolylineCollector
import com.mapconductor.compose.raster.LocalRasterLayerCollector
import com.mapconductor.core.OnCameraMoveHandler
import com.mapconductor.core.OnMapEventHandler
import com.mapconductor.core.OnMapLoadedHandler
import com.mapconductor.core.ResourceProvider
import com.mapconductor.core.map.CameraBearing
import com.mapconductor.core.map.CameraRestriction
import com.mapconductor.core.map.LocalMapOverlayRegistry
import com.mapconductor.core.map.LocalMapServiceRegistry
import com.mapconductor.core.map.LocalMapViewController
import com.mapconductor.core.map.MapCameraPosition
import com.mapconductor.core.map.MapViewStyle
import com.mapconductor.core.map.MapViewStyleEffect
import com.mapconductor.core.map.StyleMutationStore
import com.mapconductor.core.map.VectorStyleAsDesign
import com.mapconductor.core.map.VectorStyleMutationSupportKey
import com.mapconductor.core.map.VectorStyleSupportKey
import com.mapconductor.core.map.applyStyleMutations
import com.mapconductor.core.marker.MarkerDrawOrder
import com.mapconductor.core.marker.MarkerRenderingSupportKey
import com.mapconductor.core.marker.MarkerTilingOptions
import com.mapconductor.core.marker.rememberMarkerDrawOrderFrame
import com.mapconductor.maptiler.raster.MapTilerRasterHeaderInjector
import com.maptiler.maptilersdk.events.MTEvent
import com.maptiler.maptilersdk.map.MTMapOptions
import com.maptiler.maptilersdk.map.MTMapView
import com.maptiler.maptilersdk.map.MTMapViewController
import com.maptiler.maptilersdk.map.MTMapViewDelegate
import com.maptiler.maptilersdk.map.style.MTMapReferenceStyle
import com.maptiler.maptilersdk.map.types.MTData
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.launch

/**
 * MapTiler の地図を表示する Composable。他プロバイダの `*MapView` と同じ引数体系を持ち、
 * example-app の型ディスパッチ（`MapViewContainer`）からそのまま利用できる。
 *
 * MapTiler SDK は WebView（MapLibre GL JS）ベースのため、地図表示・カメラ制御・タップ/移動イベントを
 * [MTMapViewController] のブリッジ API 経由で扱う。オーバーレイ（マーカー等）の [content] は
 * GL レイヤ方式の他プロバイダとは仕組みが異なるため、本実装では基図表示とカメラ連携を主眼とし、
 * [content] は他プロバイダと同じ CompositionLocal 群の下で評価する（描画自体は行わない）。
 *
 * @param state 地図状態。デザイン・カメラ・コントローラを保持する。
 * @param onMapLoaded 地図の初期描画完了（MapTiler の `ready` イベント）で呼ばれる。
 * @param onMapClick 地図タップ時に、タップ座標付きで呼ばれる。
 * @param onCameraMoveStart / onCameraMove / onCameraMoveEnd カメラ移動の各段階で呼ばれる。
 */
@Composable
fun MapTilerMapView(
    state: MapTilerViewState,
    modifier: Modifier = Modifier,
    markerTiling: MarkerTilingOptions? = null,
    cameraRestriction: CameraRestriction? = null,
    onMapLoaded: OnMapLoadedHandler? = null,
    onMapClick: OnMapEventHandler? = null,
    onMapLongClick: OnMapEventHandler? = null,
    onCameraMoveStart: OnCameraMoveHandler? = null,
    onCameraMove: OnCameraMoveHandler? = null,
    onCameraMoveEnd: OnCameraMoveHandler? = null,
    /**
     * How the map looks, when the app states it rather than naming a design.
     *
     * A vector style *is* the basemap. `com.mapconductor:vectorstyle` builds
     * one; what happens underneath depends on this backend and the app does
     * not have to know.
     */
    style: MapViewStyle? = null,
    onStyleDiagnostics: ((List<String>) -> Unit)? = null,
    content: (@Composable MapViewScope.() -> Unit)? = null,
) {
    MapTilerMapSurface(
        state = state,
        modifier = modifier,
        markerTiling = markerTiling,
        cameraRestriction = cameraRestriction,
        onMapLoaded = onMapLoaded,
        onMapClick = onMapClick,
        onMapLongClick = onMapLongClick,
        onCameraMoveStart = onCameraMoveStart,
        onCameraMove = onCameraMove,
        onCameraMoveEnd = onCameraMoveEnd,
        style = style,
        onStyleDiagnostics = onStyleDiagnostics,
        content = content,
    )
}

/**
 * 地図と Compose オーバーレイの本体。
 *
 * MapTiler は**マーカーと InfoBubble を地図SDKではなく Compose で描く**
 * （WebView 越しの `project` で得た画素位置に [MapTilerProjectedAnnotation] として重ねる）。
 * そのため Compose を通さないホスト（React Native）でもこの層は必要になる。
 * [MapTilerMapView] と `reactnative-for-maptiler` の両方から使う。
 * android-for-longdo の `LongdoMapSurface` と同じ扱い。
 *
 * @param onControllerReady コントローラができた時点で 1 回だけ呼ばれる。
 *   RN のホストはこれを受けて共通基底へ渡す。マーカーは共通基底 →
 *   `controller.compositionMarkers()` → `controller.markers` と流れ、このオーバーレイが描く。
 */
@Composable
fun MapTilerMapSurface(
    state: MapTilerViewState,
    modifier: Modifier = Modifier,
    markerTiling: MarkerTilingOptions? = null,
    cameraRestriction: CameraRestriction? = null,
    onMapLoaded: OnMapLoadedHandler? = null,
    onMapClick: OnMapEventHandler? = null,
    @Suppress("UNUSED_PARAMETER") onMapLongClick: OnMapEventHandler? = null,
    onCameraMoveStart: OnCameraMoveHandler? = null,
    onCameraMove: OnCameraMoveHandler? = null,
    onCameraMoveEnd: OnCameraMoveHandler? = null,
    onControllerReady: ((MapTilerMapViewController) -> Unit)? = null,
    /**
     * How the map looks, when the app states it rather than naming a design.
     *
     * A vector style *is* the basemap. `com.mapconductor:vectorstyle` builds
     * one; what happens underneath depends on this backend and the app does
     * not have to know.
     */
    style: MapViewStyle? = null,
    onStyleDiagnostics: ((List<String>) -> Unit)? = null,
    content: (@Composable MapViewScope.() -> Unit)? = null,
) {
    val context = LocalContext.current
    remember(context) {
        MapTilerInitSDK.ensureInitialized(context)
        ResourceProvider.init(context)
        true
    }

    val design = state.mapDesignType

    // MapTiler は MapLibre GL そのものなので、スタイルは渡せばそのまま描ける。
    // `key(design.id)` の**外**に置く: 中に置くと、デザイン切替のたびに
    // 「新しい合成の put → 古い合成の onDispose で remove」の順で走り、
    // 登録が消える。スタイル切替はまさにこの capability が起こす。
    // 同じ理由で、スタイルを「その場で」書き換える capability も `key(design.id)` の外。
    // こちらが登録されていれば `VectorStyle` はデザイン差し替え（= WebView 作り直し）を
    // せずルールだけ送る。コントローラは `key` の中で作り直されるので、スタイルは箱越しに
    // 読む — 古い `MTStyle` を掴んだままだと、地図が捨てたスタイルに書き込むことになる。
    val liveController = remember(state) { mutableStateOf<MTMapViewController?>(null) }
    // コントローラも同じ理由で箱越し。スタイルの設置を `key` の中で呼ぶと、
    // デザイン切替ごとに dispose → install が走り、設置がデザインを変えるので止まらない。
    val liveMapController = remember(state) { mutableStateOf<MapTilerMapViewController?>(null) }
    val mutations =
        remember(state) {
            StyleMutationStore { list ->
                applyStyleMutations(
                    MapTilerStyleMutationTarget { liveController.value?.style },
                    list,
                )
            }
        }

    DisposableEffect(state) {
        state.serviceRegistry.put(
            VectorStyleSupportKey,
            VectorStyleAsDesign(
                state,
                // CUSTOM(URL) 以外は MapTiler クラウドの名前付きスタイルで、
                // キーが要るので取りに行けない。null を返して「調整するものが
                // 無い」と言わせる。
                urlOf = { design ->
                    (design.referenceStyle as? MTMapReferenceStyle.CUSTOM)?.url?.toString()
                },
            ) { url, rules ->
                MapTilerDesign(
                    id = "vector-style:$url",
                    referenceStyle = MTMapReferenceStyle.CUSTOM(URL(url)),
                    attributionRules = rules,
                )
            },
        )
        state.serviceRegistry.put(VectorStyleMutationSupportKey, mutations)
        onDispose {
            state.serviceRegistry.remove(VectorStyleSupportKey)
            state.serviceRegistry.remove(VectorStyleMutationSupportKey)
        }
    }

    // スタイルの設置も `key(design.id)` の外。何が起きるかはこのバックエンドが
    // 宣言した能力で決まる（MapTiler は文書もその場書き換えも受けられる）。
    MapViewStyleEffect(
        state = state,
        style = style,
        controller = liveMapController.value,
        onDiagnostics = onStyleDiagnostics,
    )

    // デザイン（スタイル）切替時はコントローラと WebView を作り直し、確実に新スタイルを反映する。
    key(design.id) {
        val mtController = remember { MTMapViewController(context) }
        val holder = remember(mtController) { MapTilerMapViewHolder(mtController) }
        val controller =
            remember(mtController) {
                MapTilerMapViewController(holder, mtController).also {
                    state.setController(it)
                    // レジストリの持ち主は state（react-sdk / ios-sdk と同じ）。
                    // 登録は content の合成より前に済ませる必要がある — MarkerClusterGroup は
                    // 未登録ならその場で return し、レジストリは Compose の state ではないので
                    // 後から入れても再合成が走らない。
                    state.serviceRegistry.put(MarkerRenderingSupportKey, it.markerRenderingSupport)
                    // RN のホストはここでコントローラを受け取り、共通基底へ渡す。
                    // `remember` の中なのでスタイル切替でコントローラを作り直したときだけ鳴る。
                    liveMapController.value = it
                    onControllerReady?.invoke(it)
                }
            }
        // このプロバイダは MapViewBase を通らないので、登録の取り下げもここで行う。
        // `clear()` ではなく `remove()` なのは他の capability を巻き添えにしないため。
        DisposableEffect(state) {
            onDispose { state.serviceRegistry.remove(MarkerRenderingSupportKey) }
        }

        // MTMapView destroys its WebView itself; the controller (tile-server
        // routes, overlay managers, its coroutine scope) is ours to free. Keyed
        // like the WebView, so a design change frees the one it replaces.
        DisposableEffect(controller) {
            onDispose {
                controller.destroy()
                // No MapViewBase here to do it: the state (which the app keeps) must
                // not hold on to the destroyed controller and its overlays. Only if
                // it is still the attached one -- after a design change the new
                // controller is attached before this runs.
                state.detachController(controller)
            }
        }

        // 設定を渡すだけ。**タイル経路に倒すかはコントローラが件数を見て決める**
        // （`shouldUseMarkerLayer`）。ここで `useMarkerLayer = markerTiling != null` と
        // 書くと、しきい値未満の件数でもタイル経路に落ちてマーカーが 1 つも描かれない。
        controller.markerTilingOptions = markerTiling ?: MarkerTilingOptions.Default

        // This provider builds its view itself rather than going through
        // MapViewBase, so the shared gesture dispatch has to be wired here.
        //
        // 読み込み完了フラグを key にするだけでなく、**完了までは呼ばない**。
        // これらは JS ブリッジ経由で `map` を触るので、ページ準備前に送ると
        // WebView のコンソールに `Uncaught ReferenceError: map is not defined` が出る。
        // 実害は今のところ無いが、地図が壊れたときの調査でノイズになる。
        val mapLoaded by controller.mapLoaded.collectAsState()
        LaunchedEffect(controller, state.uiSettings, mapLoaded) {
            if (!mapLoaded) return@LaunchedEffect
            controller.applyUISettings(state.uiSettings)
        }

        // 範囲制限も JS ブリッジ経由なので、ページ読み込み完了フラグを key に含める。
        LaunchedEffect(controller, cameraRestriction, mapLoaded) {
            if (!mapLoaded) return@LaunchedEffect
            controller.setCameraRestriction(cameraRestriction)
        }

        val options =
            remember(mtController) {
                val cam = state.cameraPosition
                MTMapOptions(
                    cam.position.toLngLat(),
                    MapTilerMapViewController.coreZoomToMapTiler(cam.zoom),
                    CameraBearing.toNativeHeading(cam.bearing),
                    cam.tilt,
                )
            }

        val currentState by rememberUpdatedState(state)
        val onLoaded by rememberUpdatedState(onMapLoaded)
        val onClick by rememberUpdatedState(onMapClick)
        val onMove by rememberUpdatedState(onCameraMove)
        val onMoveStart by rememberUpdatedState(onCameraMoveStart)
        val onMoveEnd by rememberUpdatedState(onCameraMoveEnd)

        val coroutineScope = rememberCoroutineScope()
        val cameraQueryInFlight = remember { AtomicBoolean(false) }
        var mapReady by remember(mtController) { mutableStateOf(false) }
        // ラスタのヘッダは WebView の要求を横取りして載せる。その WebView を探す根。
        val hostView = LocalView.current
        DisposableEffect(hostView) {
            onDispose { MapTilerRasterHeaderInjector.detach(hostView) }
        }

        DisposableEffect(mtController) {
            mtController.delegate =
                object : MTMapViewDelegate {
                    override fun onMapViewInitialized() {
                        mapReady = true
                        liveController.value = mtController
                        // 適用済みのスタイル調整はスタイルを読み込み直した時点で消える。
                        // ここが戻し場所。
                        //
                        // **このプロバイダにはスタイル読み込みの通知がこれしかない。**
                        // ブリッジが中継するイベントのうち `ready` は MapLibre の
                        // `load` の中で 1 度だけ鳴り、`styledata` はプロパティを 1 つ
                        // 変えるたびに鳴る（= 再適用が自分を呼び続ける）。Compose は
                        // デザイン切替でコントローラごと作り直すのでここで足りるが、
                        // 非 Compose ホストが `setMapDesignType` を直接呼んだ場合は
                        // 調整が落ちたままになる。
                        mutations.onStyleLoaded()
                        // 重なり順の帯の順（下から）に足し直す。
                        mtController.style?.let { MapTilerOverlayStacking.reset(it) }
                        MapTilerRasterHeaderInjector.attach(hostView)
                        controller.reapplyRasterLayers()
                        controller.reapplyGroundImages()
                        controller.reapplyPolygons()
                        controller.reapplyCircles()
                        controller.reapplyPolylines()
                        controller.mapLoaded.value = true
                        controller.dispatchInitialCameraToOverlays()
                        onLoaded?.invoke(currentState)
                    }

                    override fun onEventTriggered(
                        event: MTEvent,
                        data: MTData?,
                    ) {
                        when (event) {
                            MTEvent.ON_TAP ->
                                data?.coordinate?.toGeoPoint()?.let { point ->
                                    coroutineScope.launch {
                                        // marker → circle → groundImage → polyline → polygon → map の
                                        // カスケード。**必ずどれか 1 つだけ**が配送される（他プロバイダと同じ）。
                                        // 順序と先勝ちはコアの dispatchOverlayTap が持つ。マーカーだけは
                                        // MapTiler のタイルレンダラでヒットテストするのでここで先に見る。
                                        val markerHit =
                                            runCatching {
                                                controller.handleMarkerTap(point)
                                            }.getOrDefault(false)
                                        if (!markerHit && !controller.dispatchOverlayTap(point)) {
                                            onClick?.invoke(point)
                                        }
                                    }
                                }

                            MTEvent.ON_MOVE_START ->
                                emitCamera(
                                    coroutineScope,
                                    mtController,
                                    controller,
                                    cameraQueryInFlight,
                                    force = true,
                                ) { pos ->
                                    onMoveStart?.invoke(pos)
                                }

                            MTEvent.ON_MOVE ->
                                emitCamera(
                                    coroutineScope,
                                    mtController,
                                    controller,
                                    cameraQueryInFlight,
                                    force = false,
                                ) { pos ->
                                    onMove?.invoke(pos)
                                }

                            MTEvent.ON_MOVE_END ->
                                emitCamera(
                                    coroutineScope,
                                    mtController,
                                    controller,
                                    cameraQueryInFlight,
                                    force = true,
                                ) { pos ->
                                    currentState.updateCameraPosition(pos)
                                    coroutineScope.launch { controller.dispatchCameraToOverlays() }
                                    onMoveEnd?.invoke(pos)
                                }

                            MTEvent.ON_IDLE ->
                                // SDK はこのあとで待たせていた層を送る。1 度メインへ戻してから
                                // 並びを送り直す（MapTilerOverlayStacking.onIdle）。
                                mtController.style?.let { style ->
                                    coroutineScope.launch { MapTilerOverlayStacking.onIdle(style) }
                                }

                            else -> Unit
                        }
                    }
                }
            onDispose { mtController.delegate = null }
        }

        val overlayScope = remember { MapTilerMapViewScope() }
        val registry = remember(overlayScope) { overlayScope.buildRegistry() }
        val markers by controller.markers.collectAsState()
        val bubbles by overlayScope.bubbleFlow.collectAsState()

        // ホルダーの同期投影が使うビューの大きさ（端末ピクセル）。SDK 側の
        // `mapContainerWidthPx` は internal で外から読めないので、ここで測って渡す。
        // これが埋まらないと toScreenOffset は null のままで、RN の InfoBubble が出ない。
        var viewportSize by remember(mtController) { mutableStateOf<IntSize?>(null) }
        DisposableEffect(holder) {
            holder.viewportSizeProvider = { viewportSize }
            onDispose { holder.viewportSizeProvider = null }
        }

        // 地図と、その上に重ねるコンポーズオーバーレイ（マーカー／InfoBubble）を同一 Box に配置する。
        // MapTilerProjectedAnnotation は自身を絶対ピクセル位置へ配置するため、MTMapView と同じ Box が必要。
        Box(
            modifier = modifier.onGloballyPositioned { coords -> viewportSize = coords.size },
        ) {
            MTMapView(
                referenceStyle = design.referenceStyle,
                options = options,
                controller = mtController,
                modifier = Modifier.fillMaxSize(),
                styleVariant = design.variant,
            )

            // 地図が回って止まったら、同じ zIndex の前後を画面の上下で並べ直す。
            val drawOrderFrame = rememberMarkerDrawOrderFrame { state.cameraPosition }
            if (mapReady) {
                // 後に置いたものほど上に描かれる。zIndex が大きいほど、同じなら画面で下ほど上
                // （[MarkerDrawOrder]）。足した順には任せない。
                markers.sortedBy { MarkerDrawOrder.of(it.zIndex, it.position, drawOrderFrame) }.forEach { markerState ->
                    key(markerState.id) {
                        MapTilerMarkerOverlay(mtController, markerState)
                    }
                }
                bubbles.values.forEach { entry ->
                    key(entry.id) {
                        MapTilerInfoBubbleOverlay(mtController, entry)
                    }
                }
            }
        }

        // オーバーレイ content は他プロバイダと同じ CompositionLocal 群の下で評価する。
        // ラスターレイヤ・ポリラインは MapTiler のスタイルへ描画し、マーカー／InfoBubble は
        // 上記の MapTilerProjectedAnnotation オーバーレイとして描画される。
        content?.let { overlay ->
            CompositionLocalProvider(
                LocalMapOverlayRegistry provides registry,
                LocalMapServiceRegistry provides state.serviceRegistry,
                LocalMapViewController provides controller,
                LocalMarkerCollector provides overlayScope.markerCollector,
                LocalInfoBubbleCollector provides overlayScope.bubbleFlow,
                LocalCircleCollector provides overlayScope.circleCollector,
                LocalPolylineCollector provides overlayScope.polylineCollector,
                LocalPolygonCollector provides overlayScope.polygonCollector,
                LocalGroundImageCollector provides overlayScope.groundImageCollector,
                LocalRasterLayerCollector provides overlayScope.rasterLayerCollector,
            ) {
                with(overlayScope) { overlay() }
            }
        }

        // 地図の準備完了後にラスターレイヤ／ポリラインの合成・描画を駆動する。
        if (mapReady) {
            CollectAndRenderOverlays(registry = registry, controller = controller)

            DisposableEffect(controller) {
                overlayScope.rasterLayerCollector.setUpdateHandler { rasterLayerState ->
                    if (controller.hasRasterLayer(rasterLayerState)) {
                        controller.updateRasterLayer(rasterLayerState)
                    }
                }
                overlayScope.polylineCollector.setUpdateHandler { polylineState ->
                    if (controller.hasPolyline(polylineState)) {
                        controller.updatePolyline(polylineState)
                    }
                }
                overlayScope.polygonCollector.setUpdateHandler { polygonState ->
                    if (controller.hasPolygon(polygonState)) {
                        controller.updatePolygon(polygonState)
                    }
                }
                overlayScope.circleCollector.setUpdateHandler { circleState ->
                    if (controller.hasCircle(circleState)) {
                        controller.updateCircle(circleState)
                    }
                }
                overlayScope.groundImageCollector.setUpdateHandler { groundImageState ->
                    if (controller.hasGroundImage(groundImageState)) {
                        controller.updateGroundImage(groundImageState)
                    }
                }
                overlayScope.markerCollector.setUpdateHandler { markerState ->
                    if (controller.hasMarker(markerState)) {
                        controller.updateMarker(markerState)
                    }
                }
                onDispose {
                    overlayScope.rasterLayerCollector.setUpdateHandler(null)
                    overlayScope.polylineCollector.setUpdateHandler(null)
                    overlayScope.polygonCollector.setUpdateHandler(null)
                    overlayScope.circleCollector.setUpdateHandler(null)
                    overlayScope.groundImageCollector.setUpdateHandler(null)
                    overlayScope.markerCollector.setUpdateHandler(null)
                }
            }
        }
    }
}

/**
 * MapTiler のカメラ状態（中心・ズーム・方位・ピッチ）をブリッジ経由で取得し、[emit] へ渡す。
 *
 * [force] が false のときは前回の取得が完了するまで新規取得をスキップし、`move` の連続発火に対する
 * ブリッジ往復の過負荷を防ぐ。
 */
private fun emitCamera(
    scope: kotlinx.coroutines.CoroutineScope,
    controller: MTMapViewController,
    logicalController: MapTilerMapViewController,
    inFlight: AtomicBoolean,
    force: Boolean,
    emit: (MapCameraPosition) -> Unit,
) {
    if (!force && !inFlight.compareAndSet(false, true)) return
    if (force) inFlight.set(true)

    scope.launch {
        try {
            val center = controller.getCenter()
            val zoom = controller.getZoom()
            val bearing = controller.getBearing()
            val pitch = controller.getPitch()
            val cameraPosition =
                MapCameraPosition(
                    position = center.toGeoPoint(),
                    zoom = MapTilerMapViewController.mapTilerZoomToCore(zoom),
                    bearing = CameraBearing.bearingFromNativeHeading(bearing),
                    tilt = pitch,
                )
            // tilt < 0 の擬似表現時は、正ピッチ・前進ターゲットの生状態から論理的な負tilt・元位置へ復元する。
            val logical = logicalController.recoverLogicalCameraPosition(cameraPosition)
            // ホルダーの同期投影の入力。move-end だけでなく毎回入れる（間引くと
            // ドラッグ中に InfoBubble とマーカーが地図から遅れて付いてくる）。
            logicalController.setLatestOverlayCamera(logical)
            emit(logical)
        } catch (_: Throwable) {
            // 地図が未初期化などでブリッジ取得に失敗した場合は無視する。
        } finally {
            inFlight.set(false)
        }
    }
}
