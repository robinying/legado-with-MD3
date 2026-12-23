package io.legado.app.ui.widget.components.image.cover

import android.graphics.Paint
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.core.animateFloat
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Book
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.BlurredEdgeTreatment
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.core.graphics.withSave
import coil3.Image
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import io.legado.app.core.ui.morph.BookCoverMorphAnchors
import io.legado.app.help.coil.DefaultCoverPath
import io.legado.app.help.coil.isDefaultCoverPath
import io.legado.app.ui.theme.LegadoTheme
import io.legado.app.ui.theme.LocalAppUiConfiguration
import org.koin.compose.koinInject
import java.util.concurrent.ConcurrentHashMap
import io.legado.app.model.BookCover as BookCoverModel

private const val SharedCoverRadiusCacheMaxSize = 256
private const val CoverAspectRatioCacheMaxSize = 256

private val sharedCoverRadiusCache = mutableStateMapOf<String, Dp>()

/**
 * 封面地址 → 已成功加载过的宽高比。调用方（搜索/详情页自适应高度）用它做
 * `remember` 初始值：列表项滚出视口销毁再回来时不必先回弹到 5:7 等图重载。
 *
 * 故意用普通 Map 而不是 [mutableStateMapOf]：这里只在 remember 初始化时读一次，
 * 更新一律通过 onImageAspectRatio 回调驱动，不需要缓存本身触发重组；
 * 用快照 Map 反而会让任一封面加载成功都失效所有正在读它的组合。
 */
private val coverAspectRatioCache = ConcurrentHashMap<String, Float>()

/** 已记忆的封面宽高比；无真实封面地址（null/默认占位）时恒为 null，回落 5:7。 */
internal fun cachedCoverAspectRatio(path: String?): Float? = path?.let { coverAspectRatioCache[it] }

private fun cacheCoverAspectRatio(path: String, aspectRatio: Float) {
    coverAspectRatioCache[path] = aspectRatio
    if (coverAspectRatioCache.size > CoverAspectRatioCacheMaxSize) {
        coverAspectRatioCache.keys.firstOrNull { it != path }?.let(coverAspectRatioCache::remove)
    }
}

/**
 * 封面在源页面的圆角缓存读取入口：封面离开源页面（Visible→Visible 定格）时写入，
 * 阅读端 sharedBounds 的起始圆角由它提供，保证转场两端圆角衔接连续。
 */
internal fun sharedCoverSourceRadius(sharedCoverKey: String?): Dp? =
    sharedCoverKey?.let { sharedCoverRadiusCache[it] }

@Composable
internal fun usesDefaultBookCover(path: String?): Boolean {
    return LocalAppUiConfiguration.current.cover.useDefaultCover || isDefaultCoverPath(path)
}

@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
fun BookCoverImage(
    name: String?,
    author: String?,
    path: String?,
    modifier: Modifier = Modifier,
    sourceOrigin: String? = null,
    memoryCacheKey: String? = null,
    // 本书 bookUrl（别名缓存键）与书架本地优先标志，透传给 buildCoverImageRequest。
    bookUrl: String? = null,
    preferCache: Boolean = false,
    ignoreUseDefaultCover: Boolean = false,
    showLoadingPlaceholder: Boolean = true,
    contentScale: ContentScale = ContentScale.Crop,
    onLoadFinish: (() -> Unit)? = null,
    onSuccess: (() -> Unit)? = null,
    onError: (() -> Unit)? = null,
    sharedCoverKey: String? = null,
    sharedTransitionScope: SharedTransitionScope? = null,
    animatedVisibilityScope: AnimatedVisibilityScope? = null,
    requestBuilder: ImageRequest.Builder.() -> Unit = {},
    onImageAspectRatio: ((Float) -> Unit)? = null,
    onImageLoaded: ((Image) -> Unit)? = null,
    builtInFallback: (@Composable BoxScope.() -> Unit)? = null,
) {
    val context = LocalContext.current
    val isNight = LegadoTheme.isDark
    val coverSettings = LocalAppUiConfiguration.current.cover

    val useDefault = (!ignoreUseDefaultCover && coverSettings.useDefaultCover) ||
            path.isNullOrBlank() ||
            path == DefaultCoverPath
    val finalPath = if (useDefault) null else path
    val defaultCoverPaths =
        if (isNight) coverSettings.defaultCoverDark else coverSettings.defaultCover

    val randomPath = remember(name, author, path, isNight, defaultCoverPaths) {
        BookCoverModel.getRandomDefaultPath(
            seed = name ?: author ?: path ?: "",
            isNight = isNight
        )
    }

    val hasCustomDefault = !randomPath.isNullOrBlank()
    val customDefaultMemoryCacheKey =
        if (finalPath == null && sharedCoverKey != null) {
            "$sharedCoverKey:default:$randomPath"
        } else {
            randomPath
        }
    var isOnlineCoverLoaded by remember(finalPath) { mutableStateOf(false) }
    var onlineCoverLoadFailed by remember(finalPath) { mutableStateOf(false) }

    LaunchedEffect(finalPath) {
        if (finalPath == null) {
            isOnlineCoverLoaded = false
            onlineCoverLoadFailed = false
        }
    }

    val isUsingDefaultCover = finalPath == null || onlineCoverLoadFailed
    val showLoadingDefault = sharedCoverKey == null && !isOnlineCoverLoaded
    val showCustomDefault = hasCustomDefault &&
        !isOnlineCoverLoaded &&
        (isUsingDefaultCover || showLoadingDefault)
    val showDefaultIcon = !hasCustomDefault &&
        (
            isUsingDefaultCover ||
                (showLoadingPlaceholder && showLoadingDefault)
        )
    val coverShowsText = (if (isNight) coverSettings.showNameDark else coverSettings.showName) &&
        !name.isNullOrBlank()
    var loadedDefaultImage by remember(randomPath) { mutableStateOf<Image?>(null) }
    Box(
        modifier = modifier.then(
            with(sharedTransitionScope) {
                if (this != null && animatedVisibilityScope != null && sharedCoverKey != null) {
                    Modifier.sharedBounds(
                        sharedContentState = rememberSharedContentState(sharedCoverKey),
                        animatedVisibilityScope = animatedVisibilityScope,
                    )
                } else {
                    Modifier
                }
            }
        )
    ) {
        if (showCustomDefault) {
            AsyncImage(
                model = buildCoverImageRequest(
                    context = context,
                    data = randomPath,
                    sourceOrigin = null,
                    loadOnlyWifi = false,
                    crossfade = showLoadingPlaceholder,
                    memoryCacheKey = customDefaultMemoryCacheKey,
                ),
                contentDescription = null,
                imageLoader = koinInject(),
                contentScale = contentScale,
                modifier = Modifier.fillMaxSize(),
                onSuccess = { state ->
                    if (onImageLoaded != null && !isOnlineCoverLoaded) {
                        loadedDefaultImage = state.result.image
                        if (finalPath == null || onlineCoverLoadFailed) onImageLoaded(state.result.image)
                    }
                },
            )
        }

        if (showDefaultIcon) {
            if (builtInFallback != null) {
                builtInFallback()
            } else if (!coverShowsText) {
                Icon(
                    Icons.Default.Book,
                    contentDescription = null,
                    tint = LegadoTheme.colorScheme.secondary,
                    modifier = Modifier
                        .fillMaxSize(0.35f)
                        .align(Alignment.Center)
                )
            }
        }

        if (finalPath != null) {
            AsyncImage(
                model = buildCoverImageRequest(
                    context = context,
                    data = finalPath,
                    sourceOrigin = sourceOrigin,
                    loadOnlyWifi = coverSettings.loadOnlyOnWifi,
                    crossfade = showLoadingPlaceholder,
                    memoryCacheKey = coverMemoryCacheKey(
                        sharedCoverKey = sharedCoverKey,
                        explicitKey = memoryCacheKey,
                        path = finalPath,
                    ),
                    bookUrl = bookUrl,
                    preferCache = preferCache,
                    configure = requestBuilder,
                ),
                contentDescription = null,
                imageLoader = koinInject(),
                contentScale = contentScale,
                modifier = Modifier.fillMaxSize(),
                onSuccess = { state ->
                    val intrinsicSize = state.painter.intrinsicSize
                    val aspectRatio = intrinsicSize.width / intrinsicSize.height
                    if (aspectRatio.isFinite() && aspectRatio > 0f) {
                        // 只有真实封面按原图比例上报；默认封面/加载中/失败一律回落
                        // 调用方的 5:7。若默认封面也上报，它与真实封面并发加载时
                        // 后完成的一方会覆盖先到的正确比例。
                        finalPath?.let { cacheCoverAspectRatio(it, aspectRatio) }
                        onImageAspectRatio?.invoke(aspectRatio)
                    }
                    isOnlineCoverLoaded = true
                    onlineCoverLoadFailed = false
                    loadedDefaultImage = null
                    onImageLoaded?.invoke(state.result.image)
                    onSuccess?.invoke()
                    onLoadFinish?.invoke()
                },
                onError = {
                    isOnlineCoverLoaded = false
                    onlineCoverLoadFailed = true
                    // A custom cover might already be painted as the loading placeholder.
                    loadedDefaultImage?.let { onImageLoaded?.invoke(it) }
                    onError?.invoke()
                    onLoadFinish?.invoke()
                }
            )
        } else {
            LaunchedEffect(Unit) {
                onLoadFinish?.invoke()
            }
        }
    }
}

// 改成BookCover
@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
fun CoilBookCover(
    name: String?,
    author: String?,
    path: String?,
    radius: Dp = 4.dp,
    modifier: Modifier = Modifier.width(64.dp),
    sourceOrigin: String? = null,
    // 本书 bookUrl + 书架本地优先标志，透传给 BookCoverImage
    bookUrl: String? = null,
    preferCache: Boolean = false,
    onLoadFinish: (() -> Unit)? = null,
    onError: (() -> Unit)? = null,
    ignoreUseDefaultCover: Boolean = false,
    showLoadingPlaceholder: Boolean = true,
    sharedTransitionScope: SharedTransitionScope? = null,
    animatedVisibilityScope: AnimatedVisibilityScope? = null,
    sharedCoverKey: String? = null,
    /**
     * 内容模糊半径，作用于封面图与占位文字这些**共享元素内部的子节点**。
     *
     * 之所以要传进来而不是让调用方在外面套 `Modifier.blur`：共享元素转场时，
     * overlay 只会搬运 sharedBounds 节点自己的内容，加在祖先上的模糊会被落下，
     * 表现就是"动画一开始模糊突然没了"。
     */
    contentBlur: Dp = 0.dp,
    /**
     * 盖在封面之上的叠加层（遮罩、点阵、锁标…），渲染在共享节点**内部**。
     *
     * 放成兄弟节点的话转场时不会被 overlay 带走，会出现"装饰停在原地、只有封面在飞"。
     */
    overlayContent: (@Composable BoxScope.() -> Unit)? = null,
    badgeText: String? = null,
    showBadgeDot: Boolean = false,
    leftBottomText: String? = null,
    onImageAspectRatio: ((Float) -> Unit)? = null,
    coverShadow: Shadow? = null,
    onImageLoaded: ((Image) -> Unit)? = null,
    /** Replaces the built-in icon and text while retaining user-configured default cover art. */
    builtInFallback: (@Composable BoxScope.() -> Unit)? = null,
) {
    val coverSettings = LocalAppUiConfiguration.current.cover
    val isNight = LegadoTheme.isDark

    val useDefault = (!ignoreUseDefaultCover && coverSettings.useDefaultCover) ||
            path.isNullOrBlank() ||
            path == DefaultCoverPath
    val finalPath = if (useDefault) null else path
    val defaultCoverPaths =
        if (isNight) coverSettings.defaultCoverDark else coverSettings.defaultCover

    val randomPath = remember(name, author, path, isNight, defaultCoverPaths) {
        BookCoverModel.getRandomDefaultPath(
            seed = name ?: author ?: path ?: "",
            isNight = isNight
        )
    }

    val hasCustomDefault = !randomPath.isNullOrBlank()
    var isOnlineCoverLoaded by remember(finalPath) { mutableStateOf(false) }
    var onlineCoverLoadFailed by remember(finalPath) { mutableStateOf(false) }

    LaunchedEffect(finalPath) {
        if (finalPath == null) {
            isOnlineCoverLoaded = false
            onlineCoverLoadFailed = false
        }
    }

    val isEInkTheme = LocalAppUiConfiguration.current.appShell.eInkGlobalMode
    val defaultPalette = remember(name, author, path, isNight) {
        defaultCoverPaletteFor(
            seed = name?.trim()?.takeIf { it.isNotEmpty() }
                ?: author?.trim()?.takeIf { it.isNotEmpty() }
                ?: path,
            isNight = isNight,
        )
    }
    val showBuiltInMorandiBackdrop =
        !hasCustomDefault && !isOnlineCoverLoaded && builtInFallback == null

    val shape = rememberSharedCoverTransitionShape(
        sharedCoverKey = sharedCoverKey,
        radius = radius,
        animatedVisibilityScope = animatedVisibilityScope
    )
    val contentBlurModifier = if (contentBlur > 0.dp) {
        Modifier.blur(contentBlur, BlurredEdgeTreatment.Unbounded)
    } else {
        Modifier
    }

    val morphOriginModifier = if (sharedCoverKey == null) {
        Modifier
    } else {
        val coilDensity = LocalDensity.current
        Modifier.graphicsLayer {
            alpha = if (BookCoverMorphAnchors.isOriginCoverHidden(sharedCoverKey)) 0f else 1f
        }
            .onGloballyPositioned { coordinates ->
                BookCoverMorphAnchors.report(
                    key = sharedCoverKey,
                    bounds = coordinates.boundsInRoot(),
                    cornerRadiusPx = with(coilDensity) { radius.toPx() },
                    bookName = name,
                    author = author,
                    coverPath = finalPath ?: path,
                    sourceOrigin = sourceOrigin,
                    bookUrl = bookUrl,
                    badgeText = badgeText,
                    showBadgeDot = showBadgeDot,
                    leftBottomText = leftBottomText,
                )
            }
    }
    Box(
        modifier = modifier
            .aspectRatio(5f / 7f)
            .then(morphOriginModifier)
            .then(
                with(sharedTransitionScope) {
                    if (this != null && animatedVisibilityScope != null && sharedCoverKey != null) {
                        Modifier.sharedBounds(
                            sharedContentState = rememberSharedContentState(sharedCoverKey),
                            animatedVisibilityScope = animatedVisibilityScope,
                            clipInOverlayDuringTransition = OverlayClip(shape)
                        )
                    } else Modifier
                }
            )
            .then(
                when {
                    coverShadow != null -> Modifier.dropShadow(shape, coverShadow)
                    coverSettings.showShadow -> Modifier.shadow(4.dp, shape)
                    else -> Modifier
                }
            )
            .background(
                if (!hasCustomDefault && !isOnlineCoverLoaded) {
                    if (isEInkTheme || builtInFallback != null) {
                        LegadoTheme.colorScheme.surfaceContainerLow
                    } else {
                        defaultPalette.topStart
                    }
                } else Color.Transparent,
                shape
            )
            .clip(shape)
    ) {
        if (showBuiltInMorandiBackdrop) {
            DefaultCoverBackdrop(
                palette = defaultPalette,
                isEInkTheme = isEInkTheme,
                borderColor = LegadoTheme.colorScheme.outlineVariant,
                modifier = Modifier
                    .fillMaxSize()
                    .then(contentBlurModifier),
            )
        }
        BookCoverImage(
            name = name,
            author = author,
            path = path,
            modifier = Modifier
                .fillMaxSize()
                .then(contentBlurModifier),
            sourceOrigin = sourceOrigin,
            bookUrl = bookUrl,
            preferCache = preferCache,
            ignoreUseDefaultCover = ignoreUseDefaultCover,
            showLoadingPlaceholder = showLoadingPlaceholder,
            onImageAspectRatio = onImageAspectRatio,
            onImageLoaded = onImageLoaded,
            onSuccess = {
                isOnlineCoverLoaded = true
                onlineCoverLoadFailed = false
                onLoadFinish?.invoke()
            },
            onError = {
                isOnlineCoverLoaded = false
                onlineCoverLoadFailed = true
                onError?.invoke()
                onLoadFinish?.invoke()
            },
            sharedCoverKey = sharedCoverKey,
            builtInFallback = if (builtInFallback == null) null else {
                { Box(Modifier.fillMaxSize().then(contentBlurModifier), content = builtInFallback) }
            },
        )

        val showDefaultText =
            finalPath == null ||
            onlineCoverLoadFailed ||
            (sharedCoverKey == null && showLoadingPlaceholder && !isOnlineCoverLoaded)
        if (showDefaultText && (builtInFallback == null || hasCustomDefault)) {
            // 占位文字（默认封面上的书名/作者）也一起模糊：
            // 它露的是真实字符串，锁定态不能比正常态更清晰
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .then(contentBlurModifier)
            ) {
                CoverTextOverlay(
                    name = name,
                    author = author,
                    isNight = isNight,
                    overrideDefaultTextColor = if (showBuiltInMorandiBackdrop && !isEInkTheme) {
                        defaultPalette.textColor
                    } else {
                        null
                    },
                )
            }
        }

        // 遮罩/点阵/锁标等叠加层渲染在共享节点内部，转场时会随封面一起移动
        overlayContent?.invoke(this)
    }
}


/**
 * 转场两端的圆角形状：起点用源页面缓存下来的圆角，终点用本节点的 [radius]，
 * 期间随转场进度插值，避免两端圆角不一致时跳变。脱敏封面复用同一实现。
 *
 * 圆角值只能在**绘制期**读（[Shape.createOutline]）。以前这里直接返回插值出来的 `Dp`，
 * 于是转场那几百毫秒里每一张参与共享的封面都在逐帧重组（`remember(transitionRadius)`
 * 的形状也跟着逐帧重建）——打开/退出阅读界面时书架网格整片卡顿的直接来源。
 * 与 `ReaderSharedBounds` 的 `AnimatedCornerShape` 是同一策略。
 */
@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
internal fun rememberSharedCoverTransitionShape(
    sharedCoverKey: String?,
    radius: Dp,
    animatedVisibilityScope: AnimatedVisibilityScope?
): Shape {
    if (sharedCoverKey == null || animatedVisibilityScope == null) {
        return remember(radius) { RoundedCornerShape(radius) }
    }

    val transition = animatedVisibilityScope.transition
    val startRadius = sharedCoverRadiusCache[sharedCoverKey] ?: radius
    val animatedRadius = transition.animateFloat(
        label = "book-cover-corner-radius"
    ) { state ->
        if (state == EnterExitState.Visible) radius.value else startRadius.value
    }

    LaunchedEffect(
        sharedCoverKey,
        radius,
        transition.currentState,
        transition.targetState
    ) {
        if (
            transition.currentState == EnterExitState.Visible &&
            transition.targetState == EnterExitState.Visible
        ) {
            sharedCoverRadiusCache[sharedCoverKey] = radius
            if (sharedCoverRadiusCache.size > SharedCoverRadiusCacheMaxSize) {
                sharedCoverRadiusCache.keys
                    .firstOrNull { it != sharedCoverKey }
                    ?.let(sharedCoverRadiusCache::remove)
            }
        }
    }

    return remember(animatedRadius, radius) { SharedCoverTransitionShape(animatedRadius) }
}

/** 圆角半径延迟到绘制期才读的 [Shape]，避免动画值进组合导致每帧重组。 */
private class SharedCoverTransitionShape(
    private val animatedRadius: State<Float>,
) : Shape {
    override fun createOutline(
        size: Size,
        layoutDirection: LayoutDirection,
        density: Density,
    ): Outline = RoundedCornerShape(animatedRadius.value.dp)
        .createOutline(size, layoutDirection, density)
}

/**
 * Determine if text is primarily Latin-script.
 * Returns true if more than 30% of characters are Latin letters.
 */
private fun isLatinBasedText(text: String?): Boolean {
    if (text.isNullOrBlank()) return false
    val latinRatio = text.count { it in 'A'..'Z' || it in 'a'..'z' }.toFloat() / text.length
    return latinRatio > 0.3f
}

internal data class CoverCharDraw(
    val text: String,
    val x: Float,
    val y: Float,
)

/**
 * 按 Unicode 码点拆分字符串，避免生僻字或 emoji 代理对在竖排逐字绘制时被撕裂。
 */
internal fun String.toCodePointStrings(): List<String> {
    if (isEmpty()) return emptyList()
    val result = ArrayList<String>(length)
    var index = 0
    while (index < length) {
        val cp = codePointAt(index)
        val count = Character.charCount(cp)
        result.add(substring(index, index + count))
        index += count
    }
    return result
}

/**
 * 竖排书名排版：
 * - 所有列统一顶部基线对齐；
 * - 根据可用宽度限制最大列数，避免长书名覆盖右侧作者或溢出封面；
 * - 超出容量时在末尾替换为省略号 `…`。
 */
internal fun layoutVerticalTitleChars(
    chars: List<String>,
    leftX: Float,
    maxRightX: Float,
    topBaselineY: Float,
    bottomLimitY: Float,
    charHeight: Float,
    columnStep: Float,
): List<CoverCharDraw> {
    if (chars.isEmpty() || charHeight <= 0f || columnStep <= 0f || bottomLimitY < topBaselineY) {
        return emptyList()
    }
    val maxRowsPerCol = (((bottomLimitY - topBaselineY) / charHeight).toInt() + 1).coerceAtLeast(1)
    val maxCols = (((maxRightX - leftX) / columnStep).toInt() + 1).coerceAtLeast(1)
    val maxTotal = maxRowsPerCol * maxCols
    val displayChars = if (chars.size > maxTotal) {
        if (maxTotal == 1) listOf("…") else chars.take(maxTotal - 1) + "…"
    } else {
        chars
    }
    return displayChars.mapIndexed { idx, text ->
        val col = idx / maxRowsPerCol
        val row = idx % maxRowsPerCol
        CoverCharDraw(
            text = text,
            x = leftX + col * columnStep,
            y = topBaselineY + row * charHeight,
        )
    }
}

/**
 * 竖排作者排版：底部对齐并限制在安全区内，超长时末尾替换为 `…`。
 */
internal fun layoutVerticalAuthorChars(
    chars: List<String>,
    x: Float,
    topBaselineY: Float,
    bottomBaselineY: Float,
    charHeight: Float,
): List<CoverCharDraw> {
    if (chars.isEmpty() || charHeight <= 0f || bottomBaselineY < topBaselineY) {
        return emptyList()
    }
    val maxRows = (((bottomBaselineY - topBaselineY) / charHeight).toInt() + 1).coerceAtLeast(1)
    val displayChars = if (chars.size > maxRows) {
        if (maxRows == 1) listOf("…") else chars.take(maxRows - 1) + "…"
    } else {
        chars
    }
    val startY = (bottomBaselineY - (displayChars.size - 1) * charHeight)
        .coerceAtLeast(topBaselineY)
    return displayChars.mapIndexed { idx, text ->
        CoverCharDraw(
            text = text,
            x = x,
            y = startY + idx * charHeight,
        )
    }
}

internal data class DefaultCoverPalette(
    val topStart: Color,
    val bottomEnd: Color,
    val spineBand: Color,
    val spineCrease: Color,
    val spineHighlight: Color,
    val accentLine: Color,
    val textColor: Color,
)

private val LightDefaultCoverPalettes = listOf(
    // 暖羊皮纸
    DefaultCoverPalette(
        topStart = Color(0xFFF6F0E4),
        bottomEnd = Color(0xFFE7DBC6),
        spineBand = Color(0x146B5335),
        spineCrease = Color(0x226B5335),
        spineHighlight = Color(0x55FFFFFF),
        accentLine = Color(0x336B5335),
        textColor = Color(0xFF473828),
    ),
    // 鼠尾草绿
    DefaultCoverPalette(
        topStart = Color(0xFFE9F0EA),
        bottomEnd = Color(0xFFD3E1D6),
        spineBand = Color(0x142E4B37),
        spineCrease = Color(0x222E4B37),
        spineHighlight = Color(0x55FFFFFF),
        accentLine = Color(0x332E4B37),
        textColor = Color(0xFF2B4333),
    ),
    // 雾霾蓝
    DefaultCoverPalette(
        topStart = Color(0xFFE8EEF5),
        bottomEnd = Color(0xFFCFDCE9),
        spineBand = Color(0x14293F57),
        spineCrease = Color(0x22293F57),
        spineHighlight = Color(0x55FFFFFF),
        accentLine = Color(0x33293F57),
        textColor = Color(0xFF273C52),
    ),
    // 淡陶土
    DefaultCoverPalette(
        topStart = Color(0xFFF5EAE4),
        bottomEnd = Color(0xFFE5D0C6),
        spineBand = Color(0x145E362B),
        spineCrease = Color(0x225E362B),
        spineHighlight = Color(0x55FFFFFF),
        accentLine = Color(0x335E362B),
        textColor = Color(0xFF543329),
    ),
    // 烟灰紫
    DefaultCoverPalette(
        topStart = Color(0xFFEEEAF4),
        bottomEnd = Color(0xFFDBD3E8),
        spineBand = Color(0x143F3357),
        spineCrease = Color(0x223F3357),
        spineHighlight = Color(0x55FFFFFF),
        accentLine = Color(0x333F3357),
        textColor = Color(0xFF3C3152),
    ),
    // 青瓷灰
    DefaultCoverPalette(
        topStart = Color(0xFFE6F0F0),
        bottomEnd = Color(0xFFCEE1E1),
        spineBand = Color(0x1424474A),
        spineCrease = Color(0x2224474A),
        spineHighlight = Color(0x55FFFFFF),
        accentLine = Color(0x3324474A),
        textColor = Color(0xFF244346),
    ),
    // 暖杏米
    DefaultCoverPalette(
        topStart = Color(0xFFF6EDE2),
        bottomEnd = Color(0xFFE9D8C1),
        spineBand = Color(0x145B4124),
        spineCrease = Color(0x225B4124),
        spineHighlight = Color(0x55FFFFFF),
        accentLine = Color(0x335B4124),
        textColor = Color(0xFF4F3921),
    ),
    // 浅藕荷
    DefaultCoverPalette(
        topStart = Color(0xFFF3E8EC),
        bottomEnd = Color(0xFFE3D0D6),
        spineBand = Color(0x1457313D),
        spineCrease = Color(0x2257313D),
        spineHighlight = Color(0x55FFFFFF),
        accentLine = Color(0x3357313D),
        textColor = Color(0xFF4F2E39),
    ),
)

private val DarkDefaultCoverPalettes = listOf(
    // 深胡桃
    DefaultCoverPalette(
        topStart = Color(0xFF312A24),
        bottomEnd = Color(0xFF211C18),
        spineBand = Color(0x38000000),
        spineCrease = Color(0x55000000),
        spineHighlight = Color(0x18FFFFFF),
        accentLine = Color(0x33E8DFD1),
        textColor = Color(0xFFE8DFD1),
    ),
    // 深松绿
    DefaultCoverPalette(
        topStart = Color(0xFF233028),
        bottomEnd = Color(0xFF17211B),
        spineBand = Color(0x38000000),
        spineCrease = Color(0x55000000),
        spineHighlight = Color(0x18FFFFFF),
        accentLine = Color(0x33D7E6DB),
        textColor = Color(0xFFD7E6DB),
    ),
    // 深靛蓝
    DefaultCoverPalette(
        topStart = Color(0xFF232C38),
        bottomEnd = Color(0xFF171E27),
        spineBand = Color(0x38000000),
        spineCrease = Color(0x55000000),
        spineHighlight = Color(0x18FFFFFF),
        accentLine = Color(0x33D6E2EE),
        textColor = Color(0xFFD6E2EE),
    ),
    // 深赤陶
    DefaultCoverPalette(
        topStart = Color(0xFF352622),
        bottomEnd = Color(0xFF241916),
        spineBand = Color(0x38000000),
        spineCrease = Color(0x55000000),
        spineHighlight = Color(0x18FFFFFF),
        accentLine = Color(0x33EDDCD5),
        textColor = Color(0xFFEDDCD5),
    ),
    // 深暮紫
    DefaultCoverPalette(
        topStart = Color(0xFF2B2637),
        bottomEnd = Color(0xFF1D1926),
        spineBand = Color(0x38000000),
        spineCrease = Color(0x55000000),
        spineHighlight = Color(0x18FFFFFF),
        accentLine = Color(0x33E0DAF0),
        textColor = Color(0xFFE0DAF0),
    ),
    // 深黛青
    DefaultCoverPalette(
        topStart = Color(0xFF203032),
        bottomEnd = Color(0xFF152123),
        spineBand = Color(0x38000000),
        spineCrease = Color(0x55000000),
        spineHighlight = Color(0x18FFFFFF),
        accentLine = Color(0x33D2E6E6),
        textColor = Color(0xFFD2E6E6),
    ),
    // 深琥珀
    DefaultCoverPalette(
        topStart = Color(0xFF322B20),
        bottomEnd = Color(0xFF221C15),
        spineBand = Color(0x38000000),
        spineCrease = Color(0x55000000),
        spineHighlight = Color(0x18FFFFFF),
        accentLine = Color(0x33EBE0CE),
        textColor = Color(0xFFEBE0CE),
    ),
    // 深绛褐
    DefaultCoverPalette(
        topStart = Color(0xFF33242B),
        bottomEnd = Color(0xFF22181C),
        spineBand = Color(0x38000000),
        spineCrease = Color(0x55000000),
        spineHighlight = Color(0x18FFFFFF),
        accentLine = Color(0x33EBD8DF),
        textColor = Color(0xFFEBD8DF),
    ),
)

internal fun defaultCoverPaletteFor(
    seed: String?,
    isNight: Boolean,
): DefaultCoverPalette {
    val palettes = if (isNight) DarkDefaultCoverPalettes else LightDefaultCoverPalettes
    val index = if (seed.isNullOrEmpty()) 0 else (seed.hashCode() and Int.MAX_VALUE) % palettes.size
    return palettes[index]
}

@Composable
private fun DefaultCoverBackdrop(
    palette: DefaultCoverPalette,
    isEInkTheme: Boolean,
    borderColor: Color,
    modifier: Modifier = Modifier,
) {
    Spacer(
        modifier = modifier.drawWithCache {
            val w = size.width
            val h = size.height
            if (w <= 0f || h <= 0f) {
                return@drawWithCache onDrawBehind { }
            }
            val spineX = (w * 0.085f).coerceAtLeast(3.dp.toPx())
            val strokePx = 1.dp.toPx().coerceAtLeast(1f)
            val gradient = Brush.linearGradient(
                colors = listOf(palette.topStart, palette.bottomEnd),
                start = Offset.Zero,
                end = Offset(w, h),
            )
            onDrawBehind {
                if (isEInkTheme) {
                    drawLine(
                        color = borderColor,
                        start = Offset(spineX, 0f),
                        end = Offset(spineX, h),
                        strokeWidth = strokePx,
                    )
                } else {
                    drawRect(brush = gradient)
                    // 左侧书脊色带与折痕光影双线
                    drawRect(
                        color = palette.spineBand,
                        topLeft = Offset.Zero,
                        size = Size(spineX, h),
                    )
                    drawLine(
                        color = palette.spineCrease,
                        start = Offset(spineX, 0f),
                        end = Offset(spineX, h),
                        strokeWidth = strokePx,
                    )
                    drawLine(
                        color = palette.spineHighlight,
                        start = Offset(spineX + strokePx, 0f),
                        end = Offset(spineX + strokePx, h),
                        strokeWidth = strokePx,
                    )
                    // 底部极细装帧装饰线
                    val lineY = h * 0.925f
                    val marginX = w * 0.14f
                    drawLine(
                        color = palette.accentLine,
                        start = Offset(spineX + marginX * 0.6f, lineY),
                        end = Offset(w - marginX * 0.6f, lineY),
                        strokeWidth = strokePx * 0.8f,
                    )
                }
            }
        }
    )
}

@Composable
private fun CoverTextOverlay(
    name: String?,
    author: String?,
    isNight: Boolean,
    overrideDefaultTextColor: Color? = null,
) {
    val coverSettings = LocalAppUiConfiguration.current.cover
    val showName = if (isNight) coverSettings.showNameDark else coverSettings.showName
    val showAuthor =
        (if (isNight) coverSettings.showAuthorDark else coverSettings.showAuthor) && showName

    if (!showName && !showAuthor) return

    val secondaryColor = (overrideDefaultTextColor ?: MaterialTheme.colorScheme.secondary).toArgb()
    val textColor = if (coverSettings.useDefaultColor) {
        secondaryColor
    } else {
        if (isNight) coverSettings.textColorDark else coverSettings.textColor
    }
    val shadowColor =
        if (isNight) coverSettings.shadowColorDark else coverSettings.shadowColor
    val configIsHorizontal = coverSettings.infoOrientation == "1"
    val cleanName = name?.trim()?.takeIf { it.isNotEmpty() }
    val cleanAuthor = author?.trim()?.takeIf { it.isNotEmpty() }
    // If text contains Latin letters, force horizontal layout
    val isHorizontal = configIsHorizontal || isLatinBasedText(cleanName)

    // Paints, StaticLayout and per-character positions are built in the cache block so they are
    // rebuilt only when the size or the settings above change, not on every draw pass.
    Spacer(
        modifier = Modifier
            .fillMaxSize()
            .drawWithCache {
                val viewWidth = size.width
                val viewHeight = size.height
                if (viewWidth <= 0f || viewHeight <= 0f) {
                    return@drawWithCache onDrawBehind { }
                }

                val nameChars = if (showName && cleanName != null) {
                    cleanName.toCodePointStrings()
                } else {
                    emptyList()
                }
                val authorChars = if (showAuthor && cleanAuthor != null) {
                    cleanAuthor.toCodePointStrings()
                } else {
                    emptyList()
                }
                val adaptiveNameSize = when {
                    nameChars.size <= 6 -> viewWidth / 7.5f
                    nameChars.size <= 14 -> viewWidth / 8.5f
                    else -> viewWidth / 9.8f
                }

                val namePaint = if (nameChars.isNotEmpty()) {
                    Paint().apply {
                        isAntiAlias = true
                        textAlign = Paint.Align.CENTER
                        typeface = Typeface.DEFAULT_BOLD
                        textSize = adaptiveNameSize
                        color = textColor
                        if (coverSettings.showShadow) {
                            setShadowLayer(4f, 2f, 2f, shadowColor)
                        }
                    }
                } else null

                val nameMaxWidth = (viewWidth * 0.78f).toInt().coerceAtLeast(1)
                val nameTextPaint = if (namePaint != null && isHorizontal) {
                    TextPaint(namePaint).apply { textAlign = Paint.Align.LEFT }
                } else null
                val nameLayout = if (nameTextPaint != null && cleanName != null) {
                    StaticLayout.Builder
                        .obtain(cleanName, 0, cleanName.length, nameTextPaint, nameMaxWidth)
                        .setAlignment(Layout.Alignment.ALIGN_CENTER)
                        .setLineSpacing(0f, 1.15f)
                        .setMaxLines(3)
                        .setEllipsize(TextUtils.TruncateAt.END)
                        .build()
                } else null
                val nameLayoutX = (viewWidth - nameMaxWidth) / 2f
                val nameLayoutY = viewHeight * 0.14f

                val nameStrokePaint =
                    if (namePaint != null && !isHorizontal && coverSettings.showStroke) {
                        Paint(namePaint).apply {
                            color = Color.White.toArgb()
                            style = Paint.Style.STROKE
                            strokeWidth = namePaint.textSize / 10
                            clearShadowLayer()
                        }
                    } else null
                val nameCharDraws = if (namePaint != null && !isHorizontal) {
                    val metrics = namePaint.fontMetrics
                    val charHeight = (metrics.bottom - metrics.top) * 1.04f
                    val topBaselineY = viewHeight * 0.14f - metrics.top
                    val bottomLimitY = viewHeight * 0.86f
                    val leftX = viewWidth * 0.18f
                    val maxRightX = if (authorChars.isNotEmpty()) {
                        viewWidth * 0.70f
                    } else {
                        viewWidth * 0.84f
                    }
                    layoutVerticalTitleChars(
                        chars = nameChars,
                        leftX = leftX,
                        maxRightX = maxRightX,
                        topBaselineY = topBaselineY,
                        bottomLimitY = bottomLimitY,
                        charHeight = charHeight,
                        columnStep = namePaint.textSize * 1.24f,
                    )
                } else emptyList()

                val authorPaint = if (authorChars.isNotEmpty()) {
                    Paint().apply {
                        isAntiAlias = true
                        textAlign = Paint.Align.CENTER
                        textSize = viewWidth / 12f
                        color = textColor
                        if (coverSettings.showShadow) {
                            setShadowLayer(4f, 1f, 1f, shadowColor)
                        }
                    }
                } else null

                val authorText = if (authorPaint != null && cleanAuthor != null && isHorizontal) {
                    TextUtils.ellipsize(
                        cleanAuthor,
                        TextPaint(authorPaint),
                        viewWidth * 0.82f,
                        TextUtils.TruncateAt.END
                    ).toString()
                } else null
                val authorStrokePaint =
                    if (authorPaint != null && coverSettings.showStroke) {
                        Paint(authorPaint).apply {
                            color = Color.White.toArgb()
                            style = Paint.Style.STROKE
                            strokeWidth = authorPaint.textSize / 10
                            clearShadowLayer()
                        }
                    } else null
                val authorCharDraws = if (authorPaint != null && !isHorizontal) {
                    val metrics = authorPaint.fontMetrics
                    val charHeight = (metrics.bottom - metrics.top) * 1.04f
                    layoutVerticalAuthorChars(
                        chars = authorChars,
                        x = viewWidth * 0.85f,
                        topBaselineY = viewHeight * 0.16f - metrics.top,
                        bottomBaselineY = viewHeight * 0.88f,
                        charHeight = charHeight,
                    )
                } else emptyList()

                onDrawBehind {
                    drawIntoCanvas { canvas ->
                        val nativeCanvas = canvas.nativeCanvas

                        if (nameLayout != null && nameTextPaint != null) {
                            nativeCanvas.withSave {
                                translate(nameLayoutX, nameLayoutY)
                                if (coverSettings.showStroke) {
                                    nameTextPaint.style = Paint.Style.STROKE
                                    nameTextPaint.strokeWidth = nameTextPaint.textSize / 12
                                    val originalColor = nameTextPaint.color
                                    nameTextPaint.color = Color.White.toArgb()
                                    nameTextPaint.clearShadowLayer()
                                    nameLayout.draw(this)
                                    nameTextPaint.style = Paint.Style.FILL
                                    nameTextPaint.color = originalColor
                                    if (coverSettings.showShadow) {
                                        nameTextPaint.setShadowLayer(4f, 2f, 2f, shadowColor)
                                    }
                                }
                                nameLayout.draw(this)
                            }
                        } else if (namePaint != null) {
                            nameCharDraws.forEach { draw ->
                                if (nameStrokePaint != null) {
                                    nativeCanvas.drawText(draw.text, draw.x, draw.y, nameStrokePaint)
                                }
                                nativeCanvas.drawText(draw.text, draw.x, draw.y, namePaint)
                            }
                        }

                        if (authorPaint != null) {
                            if (authorText != null) {
                                if (authorStrokePaint != null) {
                                    nativeCanvas.drawText(
                                        authorText,
                                        viewWidth / 2f,
                                        viewHeight * 0.84f,
                                        authorStrokePaint
                                    )
                                }
                                nativeCanvas.drawText(
                                    authorText,
                                    viewWidth / 2f,
                                    viewHeight * 0.84f,
                                    authorPaint
                                )
                            } else {
                                authorCharDraws.forEach { draw ->
                                    if (authorStrokePaint != null) {
                                        nativeCanvas.drawText(
                                            draw.text,
                                            draw.x,
                                            draw.y,
                                            authorStrokePaint
                                        )
                                    }
                                    nativeCanvas.drawText(draw.text, draw.x, draw.y, authorPaint)
                                }
                            }
                        }
                    }
                }
            }
    )
}
