package com.stash.core.ui.caratulas

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.IntOffset
import kotlin.math.abs

/**
 * The one reusable cover-transition component (rama `transiciones`): when [target] changes — the
 * next song's cover — the new content replaces the old over [durationMs] with the selected
 * [transition]'s effect. One global transition for every surface that calls this; there is no
 * per-surface choice.
 *
 * The duration is always passed in by the caller (already resolved to the animation's own time
 * — two thirds of the crossfade's, or the 2 s default without it — by
 * `com.stash.core.data.prefs.CaratulasTransitionSync`); nothing here stores or fetches it.
 * With [active] false the content swaps at once, without animation — crossfade off with no
 * keep-running option, or the surface's switch off. Everything is Compose animation on the
 * device: no network, nothing remote, no bitmaps leave this box.
 *
 * The families route to their renderers: fundidos and desplazamientos ride Compose's
 * [AnimatedContent] enter/exit specs; the 3D rotations drive both faces from one explicit
 * progress; the compuestos draw the arriving cover through animated shapes (tiles, strips,
 * blinds, circles) clipped at the draw level — one content instance, drawn through up to nine
 * windows, never nine composables.
 */
@Composable
fun CaratulasTransitionBox(
    target: Any?,
    transition: CaratulasTransition,
    durationMs: Long,
    modifier: Modifier = Modifier,
    active: Boolean = true,
    content: @Composable (Any?) -> Unit,
) {
    if (!active || durationMs <= 0L) {
        Box(modifier) { content(target) }
        return
    }
    when (transition.family) {
        CaratulasFamily.ROTACION_3D -> Caratulas3dSwap(target, transition, durationMs, modifier, content)
        CaratulasFamily.COMPUESTOS -> CaratulasCompoundSwap(target, transition, durationMs, modifier, content)
        else -> CaratulasSimpleSwap(target, transition, durationMs, modifier, content)
    }
}

/** Fundidos and desplazamientos: [AnimatedContent] with the family's enter/exit specs. */
@Composable
private fun CaratulasSimpleSwap(
    target: Any?,
    type: CaratulasTransition,
    durationMs: Long,
    modifier: Modifier,
    content: @Composable (Any?) -> Unit,
) {
    val spec = tween<Float>(durationMillis = durationMs.toInt().coerceIn(1, 12_000), easing = FastOutSlowInEasing)
    val slide = tween<IntOffset>(durationMillis = durationMs.toInt().coerceIn(1, 12_000), easing = FastOutSlowInEasing)
    AnimatedContent(
        targetState = target,
        modifier = modifier,
        label = "caratulasSwap",
        transitionSpec = {
            when (type) {
                CaratulasTransition.FUNDIDO -> fadeIn(spec) togetherWith fadeOut(spec)
                CaratulasTransition.FUNDIDO_ZOOM ->
                    (fadeIn(spec) + scaleIn(animationSpec = spec, initialScale = 1.12f)) togetherWith
                        (fadeOut(spec) + scaleOut(animationSpec = spec, targetScale = 0.90f))
                CaratulasTransition.FUNDIDO_DESENFOQUE -> fadeIn(spec) togetherWith fadeOut(spec)
                CaratulasTransition.EMPUJE_ARRIBA ->
                    slideInVertically(slide) { it } togetherWith slideOutVertically(slide) { -it }
                CaratulasTransition.EMPUJE_ABAJO ->
                    slideInVertically(slide) { -it } togetherWith slideOutVertically(slide) { it }
                CaratulasTransition.EMPUJE_IZQUIERDA ->
                    slideInHorizontally(slide) { it } togetherWith slideOutHorizontally(slide) { -it }
                CaratulasTransition.EMPUJE_DERECHA ->
                    slideInHorizontally(slide) { -it } togetherWith slideOutHorizontally(slide) { it }
                CaratulasTransition.DIAPOSITIVA ->
                    (fadeIn(spec) + slideInHorizontally(slide) { it / 3 }) togetherWith
                        (fadeOut(spec) + slideOutHorizontally(slide) { -it / 6 })
                CaratulasTransition.DIAPOSITIVA_PARALAJE ->
                    (fadeIn(spec) + slideInHorizontally(slide) { it }) togetherWith
                        (fadeOut(spec) + slideOutHorizontally(slide) { it / 4 })
                CaratulasTransition.DIAPOSITIVA_DIAGONAL ->
                    (fadeIn(spec) + slideInHorizontally(slide) { it / 3 } + slideInVertically(slide) { it / 4 }) togetherWith
                        (fadeOut(spec) + slideOutHorizontally(slide) { it / 8 } + slideOutVertically(slide) { it / 8 })
                else -> fadeIn(spec) togetherWith fadeOut(spec)
            }
        },
    ) { state ->
        if (type == CaratulasTransition.FUNDIDO_DESENFOQUE) {
            // Each face blurs as it fades (the old out, the new in), on a tween matched to the
            // fade itself: the default spring here would keep wobbling after the fade lands and
            // leave the settled cover hazy. On devices without RenderEffect the blur is skipped
            // and the plain fade carries it.
            val blurMs = durationMs.toInt().coerceIn(1, 12_000)
            val blur by transition.animateFloat(
                transitionSpec = { tween(blurMs, easing = LinearEasing) },
                label = "caratulasBlur",
            ) { s ->
                if (s == state) 0f else 20f
            }
            Box(
                Modifier.graphicsLayer {
                    // The effect must clear as the blur lands on zero: leaving the last radius
                    // set keeps the settled cover blurred forever (the stuck-blur bug).
                    renderEffect = if (blur > 0.5f) BlurEffect(blur, blur, TileMode.Decal) else null
                },
            ) { content(state) }
        } else {
            content(state)
        }
    }
}

/**
 * Cubo, rotación 360 and the volteos: ONE explicit progress (0..1) drives both faces, so the
 * hand-over is deterministic — no per-face transition children left to guess their start value,
 * which is what made these stalls, pops and half-rotations before. The outgoing face swings to
 * its edge and the incoming face takes over exactly there, in the same direction, so a face is
 * never seen past ±90° where a flat plane would show its mirrored back; the swap lands at the
 * edge-on moment, with no blank frame between the two covers.
 *
 * Geometry per type, camera pulled back to 64 dp so the perspective never tears the faces:
 *  - Cubo: the outgoing hinges on its right edge and sinks into the screen while the incoming
 *    rises from that same depth hinged on its left edge — two faces of one turning cube.
 *  - Volteos (horizontal and vertical): both faces pivot at the centre and swing to the edge,
 *    the plain mirror-free card flip.
 *  - 360° spin: the outgoing runs a full half-turn (front, then hidden past its edge) and the
 *    incoming finishes the circle from the far side, so the pair sweeps the full 360° cleanly.
 */
@Composable
private fun Caratulas3dSwap(
    target: Any?,
    type: CaratulasTransition,
    durationMs: Long,
    modifier: Modifier,
    content: @Composable (Any?) -> Unit,
) {
    var settled by remember { mutableStateOf(target) }
    var swapping by remember { mutableStateOf(false) }
    val progress = remember { Animatable(0f) }
    LaunchedEffect(target, durationMs) {
        if (target == settled) return@LaunchedEffect
        swapping = true
        progress.snapTo(0f)
        try {
            progress.animateTo(1f, tween(durationMs.toInt().coerceIn(1, 12_000), easing = FastOutSlowInEasing))
        } finally {
            // Also on interruption (a faster song arrives mid-swap): land the interrupted
            // hand-over first, then the next effect restarts from a clean, flat state.
            settled = target
            swapping = false
            progress.snapTo(0f)
        }
    }
    // Cubo and the volteos swing to the edge (90°); the 360 sweep runs a full half-turn per
    // face, the pair covering the whole circle.
    val swing = if (type == CaratulasTransition.ROTACION_360) 180f else 90f
    Box(modifier) {
        // The outgoing (settled) face, rotating away while the progress runs. The angle is read
        // from the Animatable inside the layer block, so each frame is a layer update — the
        // composition does not rebuild per frame.
        Box(
            Modifier.graphicsLayer {
                val angle = -swing * progress.value
                // Cubo: la cara saliente hinge en su borde derecho. El pivot se fija con
                // TransformOrigin (fracciones del tamaño) — GraphicsLayerScope no expone pivotX.
                if (type == CaratulasTransition.CUBO) transformOrigin = TransformOrigin(1f, 0.5f)
                if (type == CaratulasTransition.VOLTEO_VERTICAL) rotationX = angle else rotationY = angle
                cameraDistance = 64f * density
                // A face gone past its edge would show its mirrored back: off with it (the 360
                // sweep's hidden second half — the incoming face covers exactly that window).
                alpha = if (abs(angle) > 90f) 0f else 1f
            },
        ) { content(settled) }
        if (swapping) {
            // The incoming face, arriving from the same depth the outgoing sank into, settling
            // flat exactly as the progress lands.
            Box(
                Modifier.graphicsLayer {
                    val angle = swing * (1f - progress.value)
                    // Cubo: la cara entrante hinge en su borde izquierdo — la misma arista del cubo.
                    if (type == CaratulasTransition.CUBO) transformOrigin = TransformOrigin(0f, 0.5f)
                    if (type == CaratulasTransition.VOLTEO_VERTICAL) rotationX = angle else rotationY = angle
                    cameraDistance = 64f * density
                    alpha = if (abs(angle) > 90f) 0f else 1f
                },
            ) { content(target) }
        }
    }
}

/**
 * Mosaico, fragmentos, franjas, persiana and the revelados: the old cover stays beneath, and
 * the arriving one is drawn over it through animated shapes — its own progress [Animatable]
 * staggered per tile, clipped at the draw level so the content is composed once.
 */
@Composable
private fun CaratulasCompoundSwap(
    target: Any?,
    type: CaratulasTransition,
    durationMs: Long,
    modifier: Modifier,
    content: @Composable (Any?) -> Unit,
) {
    var settled by remember { mutableStateOf(target) }
    var arriving by remember { mutableStateOf<Any?>(null) }
    val progress = remember { Animatable(0f) }
    val path = remember { Path() }
    LaunchedEffect(target, durationMs) {
        if (target == settled) return@LaunchedEffect
        arriving = target
        progress.snapTo(0f)
        val d = durationMs.toInt().coerceIn(1, 12_000)
        try {
            progress.animateTo(1f, tween(d, easing = LinearEasing))
        } finally {
            settled = target
            arriving = null
            progress.snapTo(0f)
        }
    }
    Box(modifier) {
        content(settled)
        val arrivingKey = arriving
        if (arrivingKey != null) {
            Box(
                Modifier
                    .matchParentSize()
                    .drawWithContent { drawCompound(type, progress.value, path) },
            ) { content(arrivingKey) }
        }
    }
}

/** One tile's own progress: each starts a little after the one before, windows overlapping. */
private fun staggered(index: Int, count: Int, p: Float): Float {
    val stagger = 0.6f
    val start = stagger * index / count
    return ((p - start) / (1f - stagger)).coerceIn(0f, 1f)
}

/** Draws the content through the compuesto's animated windows, at the draw level. */
private fun ContentDrawScope.drawCompound(type: CaratulasTransition, p: Float, path: Path) {
    val eased = FastOutSlowInEasing.transform(p)
    // drawContent() must dispatch on THIS ContentDrawScope: the clip blocks below shadow it
    // with their own plain DrawScope receiver, so the call is captured here once and the
    // blocks invoke the capture instead.
    val drawCover = { drawContent() }
    when (type) {
        CaratulasTransition.REVELADO_CIRCULAR -> {
            val r = eased * size.width.coerceAtLeast(size.height)
            val oval = Rect(
                left = size.width / 2f - r,
                top = size.height / 2f - r,
                right = size.width / 2f + r,
                bottom = size.height / 2f + r,
            )
            path.rewind()
            path.addOval(oval)
            clipPath(path) { drawCover() }
        }
        CaratulasTransition.REVELADO_ESQUINA -> {
            path.rewind()
            path.moveTo(0f, 0f)
            path.lineTo(eased * size.width, 0f)
            path.lineTo(0f, eased * size.height)
            path.close()
            clipPath(path) { drawCover() }
        }
        CaratulasTransition.MOSAICO -> {
            // Nine tiles in reading order, each growing from its own centre.
            val cw = size.width / 3f
            val ch = size.height / 3f
            for (i in 0 until 9) {
                val tp = FastOutSlowInEasing.transform(staggered(i, 9, p))
                if (tp <= 0f) continue
                val w = cw * tp
                val h = ch * tp
                val left = (i % 3) * cw + (cw - w) / 2f
                val top = (i / 3) * ch + (ch - h) / 2f
                clipRect(left, top, left + w, top + h) { drawCover() }
            }
        }
        CaratulasTransition.FRAGMENTOS -> {
            // Six vertical strips, each wiping downward, staggered.
            val cw = size.width / 6f
            for (i in 0 until 6) {
                val tp = FastOutSlowInEasing.transform(staggered(i, 6, p))
                if (tp <= 0f) continue
                clipRect(i * cw, 0f, (i + 1) * cw, size.height * tp) { drawCover() }
            }
        }
        CaratulasTransition.FRANJAS -> {
            // Five horizontal strips, each wiping rightward, staggered.
            val rh = size.height / 5f
            for (i in 0 until 5) {
                val tp = FastOutSlowInEasing.transform(staggered(i, 5, p))
                if (tp <= 0f) continue
                clipRect(0f, i * rh, size.width * tp, (i + 1) * rh) { drawCover() }
            }
        }
        CaratulasTransition.PERSIANA -> {
            // Eight blind slats, alternating the wipe's side.
            val rh = size.height / 8f
            for (i in 0 until 8) {
                val tp = FastOutSlowInEasing.transform(staggered(i, 8, p))
                if (tp <= 0f) continue
                val forward = i % 2 == 0
                val left = if (forward) 0f else size.width * (1f - tp)
                val right = if (forward) size.width * tp else size.width
                clipRect(left, i * rh, right, (i + 1) * rh) { drawCover() }
            }
        }
        else -> drawContent()
    }
}
