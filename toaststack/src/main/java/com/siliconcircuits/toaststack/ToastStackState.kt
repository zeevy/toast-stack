package com.siliconcircuits.toaststack

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The defaults a host uses for new toasts, in one immutable object: each
 * value is written once in the source, and [ToastStack.configure] changes
 * them in one write.
 */
internal data class ToastDefaults(
    val maxVisible: Int = 5,
    val position: ToastPosition = ToastPosition.TopCenter,
    val duration: ToastDuration = ToastDuration.Short,
    val swipeDismiss: SwipeDismissDirection = SwipeDismissDirection.Both,
    val animation: ToastAnimation = ToastAnimation.Slide,
    val animationConfig: ToastAnimationConfig = ToastAnimationConfig(),
    val deduplicationWindowMs: Long = 0L,
    val showRepeatCount: Boolean = true,
) {
    companion object {
        /** The library's own defaults. */
        val Standard = ToastDefaults()
    }
}

/**
 * Central state holder that manages the lifecycle of all active toasts.
 *
 * This class is the core of ToastStack. It maintains an ordered list of
 * visible toasts, enforces the maximum capacity, runs auto dismiss timers,
 * and supports pausing/resuming those timers during user interaction or
 * when the app calls [pauseAll] and [resumeAll].
 *
 * Internally, the toast list is backed by Compose's `mutableStateListOf`,
 * which is a "snapshot aware" collection. This means that whenever a toast
 * is added, removed, or the list changes in any way, Compose automatically
 * detects the change and re renders the [ToastStackHost] composable that
 * reads [toasts]. You do not need to manually trigger UI updates.
 *
 * **Threads:** every method is safe to call from any thread. Changes run on
 * the main thread: inline when called there, otherwise posted to it, so a
 * call from a background thread returns at once and takes effect a moment
 * later. Callbacks (onDismiss, onShow, actions) always run on the main thread.
 *
 * The `@Stable` annotation tells the Compose compiler that this object's
 * observable properties don't change in ways that would break comparisons,
 * which helps Compose skip unnecessary recompositions for better performance.
 *
 * @param maxVisible The maximum number of toasts that can be visible at the
 *   same time. When the limit is reached, a new toast waits in a queue
 *   (by [ToastPriority]) until a slot opens. An [ToastPriority.Urgent]
 *   toast evicts the oldest non-urgent one instead (dismissed with
 *   [DismissReason.Programmatic]). Defaults to 5.
 * @param defaultPosition The [ToastPosition] used when a toast does not
 *   explicitly specify its own position. Defaults to [ToastPosition.TopCenter].
 * @param defaultDuration The [ToastDuration] used when a toast does not
 *   explicitly specify its own duration. Defaults to [ToastDuration.Short]
 *   (2 seconds).
 * @param defaultSwipeDismiss The [SwipeDismissDirection] used when a toast
 *   does not explicitly specify its own swipe behavior. Defaults to
 *   [SwipeDismissDirection.Both] (swipeable in either direction).
 * @param deduplicationWindowMs When more than 0, a toast with the same message
 *   as a card still on screen (or waiting in the queue), shown within this many
 *   milliseconds of the last one, does not add a new card. It restarts the
 *   existing card's auto dismiss timer and adds one to its repeat count
 *   instead. Defaults to 0 (off).
 * @param showRepeatCount Whether a deduplicated card shows its repeat count,
 *   for example "(x5)" after the message. Defaults to true.
 */
@Stable
class ToastStackState(
    maxVisible: Int = ToastDefaults.Standard.maxVisible,
    defaultPosition: ToastPosition = ToastDefaults.Standard.position,
    defaultDuration: ToastDuration = ToastDefaults.Standard.duration,
    defaultSwipeDismiss: SwipeDismissDirection = ToastDefaults.Standard.swipeDismiss,
    defaultAnimation: ToastAnimation = ToastDefaults.Standard.animation,
    defaultAnimationConfig: ToastAnimationConfig = ToastDefaults.Standard.animationConfig,
    deduplicationWindowMs: Long = ToastDefaults.Standard.deduplicationWindowMs,
    showRepeatCount: Boolean = ToastDefaults.Standard.showRepeatCount
) {
    /**
     * Where the defaults below come from: the constructor values, unless
     * [ToastStackInitializer] points the auto overlay at [ToastStack.defaults],
     * so a later [ToastStack.configure] call reaches an Activity that is
     * already open. Lowering `maxVisible` this way does not remove cards
     * already on screen. The new limit applies as they are dismissed.
     */
    internal var defaults: () -> ToastDefaults = { ownDefaults }

    init {
        require(maxVisible >= 1) { "maxVisible must be at least 1, was $maxVisible" }
    }

    private val ownDefaults = ToastDefaults(
        maxVisible, defaultPosition, defaultDuration, defaultSwipeDismiss,
        defaultAnimation, defaultAnimationConfig, deduplicationWindowMs, showRepeatCount,
    )

    /**
     * True while a screen reader (touch exploration) is on. Auto dismiss
     * timers do not run then, for toasts already on screen and for new or
     * promoted ones, so each toast stays until it is dismissed. Set by
     * [ToastStackHost] from the system AccessibilityManager.
     */
    internal var pausedForAccessibility = false
        set(value) {
            if (field == value) return
            field = value
            onMain { if (value) pauseAllTimers() else resumeAllTimers() }
        }

    // Set by pauseAll() and cleared by resumeAll(). Like the screen reader
    // pause, it also holds promoted toasts and survives a touch release.
    private var pausedByApp = false

    private val timersHeld: Boolean get() = pausedForAccessibility || pausedByApp

    /**
     * Ids of the toasts a host has already shown. A host made after a
     * configuration change shows these at once, without the enter animation,
     * haptic or sound a second time.
     */
    internal val shownIds = mutableSetOf<String>()

    /**
     * Ids of the toasts whose onShow has run. Kept apart from [shownIds], so
     * a configuration change during the enter animation still runs onShow
     * once, in the new host.
     */
    internal val onShowRan = mutableSetOf<String>()

    /**
     * The clock for the dedup window and the timer pause math. A monotonic
     * clock, so a change of the wall clock does not stretch or cut a timer.
     * Tests set it to the coroutine test scheduler's time.
     */
    internal var now: () -> Long = { SystemClock.uptimeMillis() }

    val maxVisible: Int get() = defaults().maxVisible
    val defaultPosition: ToastPosition get() = defaults().position
    val defaultDuration: ToastDuration get() = defaults().duration
    val defaultSwipeDismiss: SwipeDismissDirection get() = defaults().swipeDismiss
    val defaultAnimation: ToastAnimation get() = defaults().animation
    val defaultAnimationConfig: ToastAnimationConfig get() = defaults().animationConfig
    val deduplicationWindowMs: Long get() = defaults().deduplicationWindowMs
    val showRepeatCount: Boolean get() = defaults().showRepeatCount

    // Snapshot backed list: Compose observes this collection and automatically
    // triggers recomposition when items are added or removed. This is the
    // reactive mechanism that makes toasts appear and disappear on screen.
    private val activeToasts = mutableStateListOf<ToastData>()


    // Queue for toasts that can't be shown yet because maxVisible is reached.
    // Toasts are ordered by priority (Urgent > High > Normal > Low), then by
    // insertion order within the same priority. When a visible toast is
    // dismissed, the next queued toast is promoted to the active list.
    private val pendingQueue = mutableListOf<ToastData>()

    /**
     * Read only snapshot of all currently visible toasts, ordered from
     * oldest (first shown) to newest (most recently shown).
     *
     * Returns a defensive copy so callers cannot accidentally mutate the
     * internal list. The [ToastStackHost] composable reads this property
     * during composition to decide what to render.
     */
    val toasts: List<ToastData> get() = activeToasts.toList()


    // Handles from a background show() whose toast was merged into an
    // existing card by deduplication: new id to the existing card's id.
    private val aliases = mutableMapOf<String, String>()

    // Ids of toasts shown from a background thread whose add is still
    // posted. A call on such a handle is posted too, so it runs after the add.
    private val postedIds: MutableSet<String> = ConcurrentHashMap.newKeySet()

    // Set by destroy(). A late add or onDismiss then answers at once.
    @Volatile
    private var destroyed = false

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    /**
     * Runs [block] now on the main thread, or posts it there from any other
     * thread or while a background add is still posted.
     */
    private fun onMain(block: () -> Unit) {
        // While any background add is still posted, post this call too, so
        // it runs after that add (a dismissAll() then also removes it).
        val now = Looper.myLooper() == Looper.getMainLooper() && postedIds.isEmpty()
        if (now) block() else mainHandler.post(block)
    }

    // SupervisorJob ensures that if one timer coroutine fails, it does not
    // cancel the entire scope and kill all other running timers. The scope
    // is tied to the Main (UI) dispatcher because timer callbacks modify
    // snapshot state (activeToasts), which must happen on the thread that
    // Compose uses for recomposition. Call [destroy] to cancel the scope
    // and release all resources when this state is no longer needed.
    private val supervisorJob = SupervisorJob()
    private val coroutineScope = CoroutineScope(Dispatchers.Main + supervisorJob)

    // The auto dismiss timers. Like all state here, used on the main thread only.
    private val timers = ToastTimers(coroutineScope, now = { now() }) { id ->
        removeSilently(id, DismissReason.Timeout)
    }

    /**
     * The host tag assigned to this state when it is registered with the
     * [ToastStack] global singleton. This is set internally by
     * [ToastStack.registerHost] and should not be modified by consumers.
     */
    var hostTag: String? = null
        internal set

    /**
     * Displays a new toast and returns a [ToastHandle] for it.
     *
     * The handle (or its `id`) can be used later to dismiss or update the
     * toast. If [maxVisible] toasts are already on screen, the toast waits
     * in the queue; see [ToastPriority].
     *
     * All parameters except [message] have defaults, so the simplest call
     * is just `show("Hello")`.
     *
     * @param message The primary text displayed in the toast body.
     * @param title Optional bold headline rendered above [message].
     *   When null, only the message is shown.
     * @param type The semantic [ToastType] that determines default colors
     *   and icon. Defaults to [ToastType.Default].
     * @param duration How long the toast remains visible before auto
     *   dismissing. Defaults to [defaultDuration].
     * @param position Where on screen the toast appears.
     *   Defaults to [defaultPosition].
     * @param showCloseButton Whether to render a close (X) button on the
     *   trailing edge of the toast. Defaults to false.
     * @param swipeDismiss Which horizontal directions allow swipe to dismiss.
     *   Defaults to [defaultSwipeDismiss].
     * @param style Optional [ToastStackStyle] overrides applied to this
     *   specific toast. Null fields fall through to the type defaults.
     * @param animation The enter/exit animation style for this toast.
     *   When null, uses [defaultAnimation].
     * @param animationConfig Timing and easing overrides for this toast.
     *   When null, uses [defaultAnimationConfig].
     * @param customIcon Optional composable that replaces the default icon
     *   for the toast's [type]. Useful when you need a non standard icon.
     * @param onDismiss Optional callback invoked when the toast is removed
     *   from the screen, with a [DismissReason] explaining why.
     * @return A [ToastHandle] for programmatic control, chaining callbacks,
     *   or suspending until dismissed. Use `handle.id` if you need the raw ID.
     */
    fun show(
        message: String,
        title: String? = null,
        type: ToastType = ToastType.Default,
        duration: ToastDuration = defaultDuration,
        position: ToastPosition = defaultPosition,
        showCloseButton: Boolean = false,
        swipeDismiss: SwipeDismissDirection = defaultSwipeDismiss,
        style: ToastStackStyle? = null,
        animation: ToastAnimation? = null,
        animationConfig: ToastAnimationConfig? = null,
        customIcon: (@Composable () -> Unit)? = null,
        hapticEnabled: Boolean = false,
        soundEnabled: Boolean = false,
        priority: ToastPriority = ToastPriority.Normal,
        soundUri: android.net.Uri? = null,
        onDismiss: ((DismissReason) -> Unit)? = null
    ): ToastHandle {
        val toast = ToastData(
            message = message,
            title = title,
            type = type,
            duration = duration,
            position = position,
            showCloseButton = showCloseButton,
            swipeDismiss = swipeDismiss,
            style = style,
            animation = animation,
            animationConfig = animationConfig,
            customIcon = customIcon,
            hapticEnabled = hapticEnabled,
            soundEnabled = soundEnabled,
            soundUri = soundUri,
            priority = priority,
            onDismiss = onDismiss
        )
        return enqueue(toast)
    }

    /**
     * Convenience method that shows a [ToastType.Success] toast with a
     * check circle icon. Its colors follow the [ToastColorSource].
     *
     * @param message The body text (e.g., "File uploaded successfully").
     * @param title Optional headline above the message.
     * @return A [ToastHandle] for programmatic control and chaining.
     */
    fun success(
        message: String,
        title: String? = null,
        duration: ToastDuration = defaultDuration,
        position: ToastPosition = defaultPosition,
        onDismiss: ((DismissReason) -> Unit)? = null
    ): ToastHandle = show(message, title, ToastType.Success, duration, position, onDismiss = onDismiss)

    /**
     * Convenience method that shows a [ToastType.Error] toast with a
     * error icon. Its colors follow the [ToastColorSource].
     *
     * @param message The body text (e.g., "Connection failed").
     * @param title Optional headline above the message.
     * @return A [ToastHandle] for programmatic control and chaining.
     */
    fun error(
        message: String,
        title: String? = null,
        duration: ToastDuration = defaultDuration,
        position: ToastPosition = defaultPosition,
        onDismiss: ((DismissReason) -> Unit)? = null
    ): ToastHandle = show(message, title, ToastType.Error, duration, position, onDismiss = onDismiss)

    /**
     * Convenience method that shows a [ToastType.Warning] toast with an
     * warning triangle icon. Its colors follow the [ToastColorSource].
     *
     * @param message The body text (e.g., "Low storage space").
     * @param title Optional headline above the message.
     * @return A [ToastHandle] for programmatic control and chaining.
     */
    fun warning(
        message: String,
        title: String? = null,
        duration: ToastDuration = defaultDuration,
        position: ToastPosition = defaultPosition,
        onDismiss: ((DismissReason) -> Unit)? = null
    ): ToastHandle = show(message, title, ToastType.Warning, duration, position, onDismiss = onDismiss)

    /**
     * Convenience method that shows a [ToastType.Info] toast with a
     * info circle icon. Its colors follow the [ToastColorSource].
     *
     * @param message The body text (e.g., "Update available").
     * @param title Optional headline above the message.
     * @return A [ToastHandle] for programmatic control and chaining.
     */
    fun info(
        message: String,
        title: String? = null,
        duration: ToastDuration = defaultDuration,
        position: ToastPosition = defaultPosition,
        onDismiss: ((DismissReason) -> Unit)? = null
    ): ToastHandle = show(message, title, ToastType.Info, duration, position, onDismiss = onDismiss)

    /**
     * Shows a toast with fully custom content provided as a `@Composable`
     * lambda, replacing the default icon + text + action layout entirely.
     *
     * The custom content still inherits swipe to dismiss, auto dismiss
     * timer, close button, and animation behavior from the toast config.
     * Use this when the built in layout doesn't fit your needs.
     *
     * The lambda receives the full width constraint of the toast card.
     * Minimum height is enforced internally (48dp) to ensure the toast
     * remains tappable and visible.
     *
     * ```
     * toastState.showCustom(
     *     duration = ToastDuration.Long,
     *     position = ToastPosition.BottomCenter
     * ) {
     *     Row {
     *         Image(...)
     *         Column {
     *             Text("Custom title")
     *             Text("Custom body with any layout")
     *         }
     *     }
     * }
     * ```
     *
     * @param duration How long the toast stays visible.
     * @param position Where on screen the toast appears.
     * @param showCloseButton Whether to show the close (X) button.
     * @param swipeDismiss Which swipe directions dismiss the toast.
     * @param style Visual overrides for the card background, shape, etc.
     * @param content The composable lambda that renders the toast body.
     * @return A [ToastHandle] for programmatic control and chaining.
     */
    fun showCustom(
        duration: ToastDuration = defaultDuration,
        position: ToastPosition = defaultPosition,
        showCloseButton: Boolean = false,
        swipeDismiss: SwipeDismissDirection = defaultSwipeDismiss,
        style: ToastStackStyle? = null,
        animation: ToastAnimation? = null,
        onDismiss: ((DismissReason) -> Unit)? = null,
        content: @Composable () -> Unit
    ): ToastHandle {
        val toast = ToastData(
            message = "",
            duration = duration,
            position = position,
            showCloseButton = showCloseButton,
            swipeDismiss = swipeDismiss,
            style = style,
            animation = animation,
            customContent = content,
            onDismiss = onDismiss
        )
        return enqueue(toast)
    }

    /**
     * Shows a toast and suspends until it is dismissed, returning the
     * [DismissReason] that caused the removal.
     *
     * This is the coroutine friendly alternative to passing an `onDismiss`
     * callback. It works naturally inside `viewModelScope.launch { }` or
     * any other coroutine scope:
     * ```
     * viewModelScope.launch {
     *     val reason = toastState.showAndAwait("Confirm delete?")
     *     if (reason == DismissReason.Timeout) {
     *         // User did not interact
     *     }
     * }
     * ```
     *
     * If the coroutine is cancelled while waiting (e.g., the ViewModel
     * is cleared or the scope is cancelled), the toast is automatically
     * dismissed with [DismissReason.Programmatic] so it doesn't stay
     * on screen with no one observing it.
     *
     * @return The [DismissReason] explaining why the toast was removed.
     */
    suspend fun showAndAwait(
        message: String,
        title: String? = null,
        type: ToastType = ToastType.Default,
        duration: ToastDuration = defaultDuration,
        position: ToastPosition = defaultPosition,
        showCloseButton: Boolean = false,
        swipeDismiss: SwipeDismissDirection = defaultSwipeDismiss,
        style: ToastStackStyle? = null,
        animation: ToastAnimation? = null,
        animationConfig: ToastAnimationConfig? = null,
        customIcon: (@Composable () -> Unit)? = null,
        hapticEnabled: Boolean = false,
        soundEnabled: Boolean = false,
        soundUri: android.net.Uri? = null,
        priority: ToastPriority = ToastPriority.Normal
    ): DismissReason {
        val handle = show(
            message = message,
            title = title,
            type = type,
            duration = duration,
            position = position,
            showCloseButton = showCloseButton,
            swipeDismiss = swipeDismiss,
            style = style,
            animation = animation,
            animationConfig = animationConfig,
            customIcon = customIcon,
            hapticEnabled = hapticEnabled,
            soundEnabled = soundEnabled,
            soundUri = soundUri,
            priority = priority
        )
        return handle.await()
    }

    // -- String resource overloads --

    /**
     * Shows a toast using an Android string resource ID instead of a
     * raw string. The resource is resolved via [StringResolver] using
     * the application context captured by [ToastStackHost].
     *
     * @param messageRes The string resource ID (e.g., `R.string.saved`).
     * @param formatArgs Optional format arguments for the string resource.
     * @return A [ToastHandle] for programmatic control and chaining.
     */
    fun show(
        @androidx.annotation.StringRes messageRes: Int,
        vararg formatArgs: Any,
        title: String? = null,
        type: ToastType = ToastType.Default,
        duration: ToastDuration = defaultDuration,
        position: ToastPosition = defaultPosition,
        showCloseButton: Boolean = false,
        onDismiss: ((DismissReason) -> Unit)? = null
    ): ToastHandle {
        val message = StringResolver.resolve(messageRes, *formatArgs)
        return show(message, title, type, duration, position, showCloseButton, onDismiss = onDismiss)
    }

    /**
     * Shows a [ToastType.Success] toast from a string resource.
     */
    fun success(
        @androidx.annotation.StringRes messageRes: Int,
        vararg formatArgs: Any,
        title: String? = null,
        onDismiss: ((DismissReason) -> Unit)? = null
    ): ToastHandle {
        val message = StringResolver.resolve(messageRes, *formatArgs)
        return success(message, title, onDismiss = onDismiss)
    }

    /**
     * Shows a [ToastType.Error] toast from a string resource.
     */
    fun error(
        @androidx.annotation.StringRes messageRes: Int,
        vararg formatArgs: Any,
        title: String? = null,
        onDismiss: ((DismissReason) -> Unit)? = null
    ): ToastHandle {
        val message = StringResolver.resolve(messageRes, *formatArgs)
        return error(message, title, onDismiss = onDismiss)
    }

    /**
     * Shows a [ToastType.Warning] toast from a string resource.
     */
    fun warning(
        @androidx.annotation.StringRes messageRes: Int,
        vararg formatArgs: Any,
        title: String? = null,
        onDismiss: ((DismissReason) -> Unit)? = null
    ): ToastHandle {
        val message = StringResolver.resolve(messageRes, *formatArgs)
        return warning(message, title, onDismiss = onDismiss)
    }

    /**
     * Shows a [ToastType.Info] toast from a string resource.
     */
    fun info(
        @androidx.annotation.StringRes messageRes: Int,
        vararg formatArgs: Any,
        title: String? = null,
        onDismiss: ((DismissReason) -> Unit)? = null
    ): ToastHandle {
        val message = StringResolver.resolve(messageRes, *formatArgs)
        return info(message, title, onDismiss = onDismiss)
    }

    /**
     * Adds a [ToastData] to the visible stack or the pending queue,
     * depending on capacity and priority.
     *
     * **Priority behavior:**
     * - [ToastPriority.Urgent]: bypasses the queue entirely and displays
     *   immediately. If at capacity, the oldest non urgent active toast is
     *   evicted to make room.
     * - [ToastPriority.High]: inserted ahead of Normal and Low toasts in
     *   the queue, but still waits for a slot to open.
     * - [ToastPriority.Normal] / [ToastPriority.Low]: queued in FIFO order
     *   within their priority group when at capacity.
     *
     * When a visible toast is dismissed (by any means), the next toast in
     * the queue is automatically promoted to the active list via
     * [promoteFromQueue].
     *
     * @param toast The fully configured toast to add.
     * @return A [ToastHandle] wrapping the toast's ID and this state.
     */
    internal fun enqueue(incoming: ToastData): ToastHandle {
        if (Looper.myLooper() == Looper.getMainLooper()) return enqueueOnMain(incoming)
        // The id exists already, so the handle can go back at once.
        postedIds += incoming.id
        mainHandler.post {
            postedIds -= incoming.id
            val handle = enqueueOnMain(incoming)
            if (handle.id != incoming.id) aliases[incoming.id] = handle.id
        }
        return ToastHandle(incoming.id, this)
    }

    private fun enqueueOnMain(incoming: ToastData): ToastHandle {
        if (destroyed) {
            incoming.onDismiss?.invoke(DismissReason.Programmatic)
            return ToastHandle(incoming.id, this)
        }
        // Defaults that come from elsewhere can change later (the auto overlay
        // reads them from ToastStack). Save the animation on the toast now, so
        // a card already on screen keeps how it animates out.
        val saveAnimation = defaults() !== ownDefaults
        val toast = incoming.copy(
            animation = if (saveAnimation) incoming.animation ?: defaultAnimation else incoming.animation,
            animationConfig = if (saveAnimation) incoming.animationConfig ?: defaultAnimationConfig else incoming.animationConfig,
            lastShownAt = now(),
        )

        // Duplicate detection: if the same message was shown within the
        // deduplication window and its card is still on screen or queued,
        // update that card instead of adding a new one. This prevents a stack
        // of identical cards when the same event fires many times in a row.
        if (deduplicationWindowMs > 0 && toast.message.isNotEmpty()) {
            val existing = bumpRepeat(toast)
            if (existing != null) return ToastHandle(existing.id, this)
        }

        // A raised maxVisible (ToastStack.configure) may have left room
        // that queued toasts take first.
        promoteFromQueue()
        if (activeToasts.size < maxVisible) {
            // Slot available: show immediately regardless of priority.
            activeToasts.add(toast)
            scheduleAutoDismiss(toast)
        } else if (toast.priority == ToastPriority.Urgent) {
            // Urgent bypasses the queue. Evict the oldest non urgent toast
            // to make room. If all active toasts are urgent, evict the oldest.
            val evictTarget = activeToasts.firstOrNull { it.priority != ToastPriority.Urgent }
                ?: activeToasts.firstOrNull()
            // The urgent toast takes the freed slot, so nothing is promoted
            // from the queue. The evicted toast's onDismiss runs once the
            // urgent toast is in, so a show() from it cannot take the slot.
            val evicted = evictTarget?.let { takeOut(it.id, promote = false) }
            activeToasts.add(toast)
            scheduleAutoDismiss(toast)
            evicted?.onDismiss?.invoke(DismissReason.Programmatic)
        } else {
            // At capacity and not urgent: add to the pending queue.
            // Insert based on priority: High before Normal, Normal before Low.
            val insertIndex = pendingQueue.indexOfFirst { it.priority.ordinal < toast.priority.ordinal }
            if (insertIndex == -1) {
                pendingQueue.add(toast)
            } else {
                pendingQueue.add(insertIndex, toast)
            }
        }
        return ToastHandle(toast.id, this)
    }

    /**
     * Handles a duplicate of an active or queued toast with the same
     * [message]: adds one to its repeat count (when [showRepeatCount] is on)
     * and, for an active toast, restarts its auto dismiss timer so it stays
     * on screen while the event keeps repeating. The card keeps its own
     * look, actions and onShow; the [incoming] toast's onDismiss is added
     * after the card's own, so both run.
     *
     * @return The existing toast, or null if no card has this message.
     */
    private fun bumpRepeat(incoming: ToastData): ToastData? {
        val message = incoming.message
        val now = incoming.lastShownAt
        val count = if (showRepeatCount) 1 else 0
        fun merge(card: ToastData) = card.copy(repeatCount = card.repeatCount + count, lastShownAt = now)
            .let { merged -> incoming.onDismiss?.let { merged.withOnDismiss(it) } ?: merged }
        // The window counts from the card's last show or repeat.
        fun inWindow(card: ToastData) = now - card.lastShownAt < deduplicationWindowMs
        // An older card with the same message, out of its window, does not
        // hide a newer one that is still in it.
        val activeIndex = activeToasts.indexOfFirst { it.message == message && inWindow(it) }
        if (activeIndex != -1) {
            val current = activeToasts[activeIndex]
            val updated = merge(current)
            activeToasts[activeIndex] = updated
            if (updated.duration != ToastDuration.Indefinite) timers.restart(updated.id, updated.duration.millis)
            return updated
        }
        val queuedIndex = pendingQueue.indexOfFirst { it.message == message && inWindow(it) }
        if (queuedIndex != -1) {
            val current = pendingQueue[queuedIndex]
            return merge(current).also { pendingQueue[queuedIndex] = it }
        }
        return null
    }

    /**
     * Moves queued toasts to the active list while there is room.
     *
     * Called whenever a visible toast is removed, before a new toast is
     * added, and when [ToastStack.configure] changes the defaults. If the
     * queue is empty, this is a no-op.
     */
    private fun promoteFromQueue() {
        while (pendingQueue.isNotEmpty() && activeToasts.size < maxVisible) {
            val next = pendingQueue.removeAt(0)
            activeToasts.add(next)
            scheduleAutoDismiss(next)
        }
    }

    /** Lets queued toasts in when a raised maxVisible left room. Called by [ToastStack.configure]. */
    internal fun promoteQueued() = onMain { if (!destroyed) promoteFromQueue() }

    /**
     * Applies [transform] to the toast with [id], whether it is on screen
     * or still waiting in the queue. Ignored when no toast has that id
     * (already dismissed). The [ToastHandle] chaining calls go through here.
     */
    private fun updateToast(handleId: String, transform: (ToastData) -> ToastData) = onMain {
        updateToastNow(handleId, transform)
    }

    /** Returns false when no toast has that id, on screen or queued. */
    private fun updateToastNow(handleId: String, transform: (ToastData) -> ToastData): Boolean {
        val id = aliases[handleId] ?: handleId
        val index = activeToasts.indexOfFirst { it.id == id }
        if (index != -1) {
            activeToasts[index] = transform(activeToasts[index])
            return true
        }
        val queuedIndex = pendingQueue.indexOfFirst { it.id == id }
        if (queuedIndex == -1) return false
        pendingQueue[queuedIndex] = transform(pendingQueue[queuedIndex])
        return true
    }

    /**
     * Adds [callback] after the toast's current onDismiss callback, so both
     * run. Used by [ToastHandle.onDismiss] and [ToastHandle.await]. When the
     * toast has already gone (or the state is destroyed), [callback] runs at
     * once with [DismissReason.Programmatic], so an await() never hangs.
     */
    internal fun addOnDismiss(id: String, callback: (DismissReason) -> Unit) = onMain {
        val added = !destroyed && updateToastNow(id) { it.withOnDismiss(callback) }
        if (!added) callback(DismissReason.Programmatic)
    }

    /** Sets the onShow callback. Used by [ToastHandle.onShow]. */
    internal fun updateToastOnShow(id: String, callback: () -> Unit) =
        updateToast(id) { it.copy(onShow = callback) }

    /**
     * Adds or replaces the action button. Used by [ToastHandle.withAction].
     * The toast is dismissed with [DismissReason.Action] after [onClick] fires.
     */
    internal fun updateToastAction(id: String, label: String, onClick: () -> Unit) =
        updateToast(id) { it.copy(actionLabel = label, onAction = onClick) }

    /** Adds or replaces the secondary action. Used by [ToastHandle.withSecondaryAction]. */
    internal fun updateToastSecondaryAction(id: String, label: String, onClick: () -> Unit) =
        updateToast(id) { it.copy(secondaryActionLabel = label, onSecondaryAction = onClick) }

    /**
     * Updates the progress value (0f to 1f) and, when given, the [label].
     * Used by [ToastHandle.updateProgress].
     */
    internal fun updateToastProgress(id: String, progress: Float, label: String? = null) =
        updateToast(id) {
            if (label != null) it.copy(progress = progress, progressLabel = label) else it.copy(progress = progress)
        }

    /**
     * Shows a [ToastType.Loading] toast with an indeterminate progress
     * indicator. The toast defaults to [ToastDuration.Indefinite] since
     * loading operations have no predetermined end time.
     *
     * Use the returned [ToastHandle] to update progress or dismiss the
     * toast when the operation completes:
     * ```
     * val handle = toastState.loading("Uploading...")
     * handle.updateProgress(0.5f, "50% complete")
     * // When done:
     * handle.dismiss()
     * toastState.success("Upload complete")
     * ```
     *
     * @param message The body text (e.g., "Uploading...").
     * @param title Optional headline above the message.
     * @return A [ToastHandle] for updating progress and dismissing.
     */
    fun loading(
        message: String,
        title: String? = null,
        position: ToastPosition = defaultPosition,
        onDismiss: ((DismissReason) -> Unit)? = null
    ): ToastHandle = show(
        message = message,
        title = title,
        type = ToastType.Loading,
        duration = ToastDuration.Indefinite,
        position = position,
        onDismiss = onDismiss
    )

    /**
     * Removes a single toast by its [id], on screen or still queued.
     *
     * If the toast has an `onDismiss` callback, it will be invoked with
     * the provided [reason]. If the [id] does not match any toast, this
     * call is silently ignored.
     *
     * @param id The unique identifier returned by [show] when the toast was created.
     * @param reason Why the toast is being dismissed. Defaults to
     *   [DismissReason.Programmatic] since this is a code initiated removal.
     */
    fun dismiss(id: String, reason: DismissReason = DismissReason.Programmatic) = onMain {
        removeSilently(aliases[id] ?: id, reason)
    }

    /**
     * Removes every toast at once, on screen and queued.
     *
     * Each toast's `onDismiss` callback (if set) is invoked with
     * [DismissReason.Programmatic]. All auto dismiss timers are cancelled.
     * After this call, [toasts] will be empty.
     */
    fun dismissAll() = onMain {
        val snapshot = activeToasts.toList() + pendingQueue
        activeToasts.clear()
        pendingQueue.clear()
        shownIds.clear()
        onShowRan.clear()
        aliases.clear()
        snapshot.forEach { timers.clear(it.id) }
        // User code runs last, so a callback that throws cannot leave
        // timers running.
        snapshot.forEach { it.onDismiss?.invoke(DismissReason.Programmatic) }
    }

    /**
     * Pauses the auto dismiss timer for a specific toast.
     *
     * This is called when the user starts interacting with a toast (e.g.,
     * begins dragging it). The remaining time is saved so that [resumeTimer]
     * can restart from where it left off rather than resetting the full
     * duration.
     *
     * Safe to call multiple times for the same toast. If the timer is
     * already paused, subsequent calls are ignored.
     *
     * @param id The unique identifier of the toast whose timer should pause.
     */
    fun pauseTimer(id: String) = onMain { timers.pause(id) }

    /**
     * Resumes a previously paused auto dismiss timer.
     *
     * Restarts the coroutine delay with whatever time was remaining when
     * [pauseTimer] was called. If the timer was never paused or the toast
     * no longer exists, this call is silently ignored. It is also ignored
     * while [pauseAll] is in effect or a screen reader is on.
     *
     * @param id The unique identifier of the toast whose timer should resume.
     */
    fun resumeTimer(id: String) = onMain {
        // A touch release must not undo the screen reader pause or pauseAll().
        if (timersHeld || activeToasts.none { it.id == id }) return@onMain
        timers.resume(id)
    }

    /**
     * Pauses the auto dismiss timer for every active toast.
     *
     * The library does not call this by itself. An app can call it, for
     * example from Activity.onPause, so toasts don't expire while the user
     * can't see them, and call [resumeAll] when the app returns. Until then,
     * new and promoted toasts also start paused, and a touch release on a
     * card does not restart its timer.
     */
    fun pauseAll() = onMain {
        pausedByApp = true
        pauseAllTimers()
    }

    /**
     * Resumes the auto dismiss timer for every paused toast.
     *
     * Typically called when the app returns to the foreground
     * (Activity's onResume) to continue the countdowns that were
     * paused by [pauseAll]. While a screen reader is on, the timers stay
     * paused.
     */
    fun resumeAll() = onMain {
        pausedByApp = false
        resumeAllTimers()
    }

    private fun pauseAllTimers() = activeToasts.forEach { timers.pause(it.id) }

    // Nothing resumes while the screen reader or the app still holds the timers.
    private fun resumeAllTimers() {
        if (timersHeld) return
        activeToasts.forEach { timers.resume(it.id) }
    }

    /**
     * Cancels all running timer coroutines, removes every toast (on screen
     * and queued) with its `onDismiss` called as [DismissReason.Programmatic],
     * and shuts down the internal coroutine scope.
     *
     * Call this when the [ToastStackState] is no longer needed to prevent
     * memory leaks from orphaned coroutines that would otherwise keep
     * references to this object alive. After calling destroy, the state
     * should not be used again.
     *
     * When using [rememberToastStackState], the [ToastStackHost] calls
     * this automatically when it leaves the composition tree. If you
     * manage the state manually (e.g., in a ViewModel), call this from
     * `onCleared()`.
     */
    fun destroy() {
        destroyed = true
        coroutineScope.cancel()
        // Fires onDismiss(Programmatic) for every toast, so await() callers resume.
        dismissAll()
    }

    // --- Private helpers ---

    /**
     * Removes a toast, on screen or queued, cancels its timer, and invokes
     * its `onDismiss` callback. If no toast matches the given [id], the
     * call is silently ignored.
     */
    private fun removeSilently(id: String, reason: DismissReason) {
        val toast = takeOut(id, promote = true) ?: return
        // User code runs last, so a callback that throws cannot leave the
        // queue unpromoted.
        toast.onDismiss?.invoke(reason)
    }

    /**
     * Removes a toast, on screen or queued, and its timer, without calling
     * user code. When [promote] is true, a toast leaving the screen lets
     * the next queued toast in. Returns the removed toast, or null.
     */
    private fun takeOut(id: String, promote: Boolean): ToastData? {
        val active = activeToasts.find { it.id == id }
        val toast = active ?: pendingQueue.find { it.id == id } ?: return null
        aliases.values.removeAll { it == id }
        if (active != null) {
            activeToasts.remove(active)
            shownIds.remove(id)
            onShowRan.remove(id)
            timers.clear(id)
            if (promote) promoteFromQueue()
        } else {
            pendingQueue.remove(toast)
        }
        return toast
    }

    /**
     * Starts the auto dismiss timer for a newly added toast.
     * Toasts with [ToastDuration.Indefinite] skip the timer entirely.
     */
    private fun scheduleAutoDismiss(toast: ToastData) {
        if (toast.duration == ToastDuration.Indefinite) return
        // While a screen reader is on or the app paused all, start paused
        // with the full time kept.
        if (timersHeld) timers.startPaused(toast.id, toast.duration.millis)
        else timers.start(toast.id, toast.duration.millis)
    }
}

/** This toast with [callback] run after its current onDismiss, so both run. */
private fun ToastData.withOnDismiss(callback: (DismissReason) -> Unit): ToastData {
    val existing = onDismiss
    return copy(onDismiss = { reason ->
        existing?.invoke(reason)
        callback(reason)
    })
}

/**
 * The auto dismiss timers of one [ToastStackState]. Each toast with a finite
 * duration gets a coroutine that calls [onExpire] when its time runs out.
 * A timer can pause and later resume with the time that was left. Used on
 * the main thread only.
 */
internal class ToastTimers(
    private val scope: CoroutineScope,
    private val now: () -> Long,
    private val onExpire: (id: String) -> Unit,
) {
    private val jobs = mutableMapOf<String, Job>()
    private val paused = mutableSetOf<String>()
    private val remaining = mutableMapOf<String, Long>()
    private val startedAt = mutableMapOf<String, Long>()

    /** Starts (or restarts) the timer for [id] with [millis] to run. */
    fun start(id: String, millis: Long) {
        clear(id)
        remaining[id] = millis
        startedAt[id] = now()
        jobs[id] = scope.launch {
            delay(millis)
            onExpire(id)
        }
    }

    /** Sets up the timer for [id] paused, with [millis] for when it resumes. */
    fun startPaused(id: String, millis: Long) {
        clear(id)
        remaining[id] = millis
        paused += id
    }

    /** Pauses a running timer and keeps the time that was left. */
    fun pause(id: String) {
        if (id in paused) return
        val job = jobs[id] ?: return
        val started = startedAt[id] ?: return
        val total = remaining[id] ?: return
        remaining[id] = (total - (now() - started)).coerceAtLeast(0L)
        paused += id
        job.cancel()
        jobs.remove(id)
    }

    /** Resumes a paused timer with the time that was left. */
    fun resume(id: String) {
        if (id !in paused) return
        val left = remaining[id] ?: return
        start(id, left)
    }

    /** Gives [id] the full [millis] again; a paused timer stays paused. */
    fun restart(id: String, millis: Long) {
        if (id in paused) remaining[id] = millis else start(id, millis)
    }

    /** Stops the timer for [id] and forgets it. */
    fun clear(id: String) {
        jobs.remove(id)?.cancel()
        remaining.remove(id)
        startedAt.remove(id)
        paused.remove(id)
    }
}

/**
 * Creates and remembers a [ToastStackState] that is scoped to the current
 * composition.
 *
 * In Jetpack Compose, `remember` preserves a value across recompositions
 * (the process where Compose rebuilds the UI tree when state changes).
 * This means the [ToastStackState] instance is created once and reused,
 * so toasts are not lost during recomposition.
 *
 * However, `remember` does NOT survive configuration changes like device
 * rotation, which destroys and recreates the Activity. If you need toasts
 * to survive rotation, create the [ToastStackState] inside a ViewModel
 * and pass it to [ToastStackHost] directly.
 *
 * @param maxVisible Maximum visible toast count. See [ToastStackState.maxVisible].
 * @param defaultPosition Default screen position. See [ToastStackState.defaultPosition].
 * @param defaultDuration Default display duration. See [ToastStackState.defaultDuration].
 * @param defaultSwipeDismiss Default swipe behavior. See [ToastStackState.defaultSwipeDismiss].
 * @param defaultAnimation Default animation style. See [ToastStackState.defaultAnimation].
 * @param defaultAnimationConfig Default animation timing. See [ToastStackState.defaultAnimationConfig].
 * @param deduplicationWindowMs Duplicate message window. See [ToastStackState.deduplicationWindowMs].
 * @param showRepeatCount Show "(xN)" on repeated cards. See [ToastStackState.showRepeatCount].
 * @return A remembered [ToastStackState] instance.
 */
@Composable
fun rememberToastStackState(
    maxVisible: Int = ToastDefaults.Standard.maxVisible,
    defaultPosition: ToastPosition = ToastDefaults.Standard.position,
    defaultDuration: ToastDuration = ToastDefaults.Standard.duration,
    defaultSwipeDismiss: SwipeDismissDirection = ToastDefaults.Standard.swipeDismiss,
    defaultAnimation: ToastAnimation = ToastDefaults.Standard.animation,
    defaultAnimationConfig: ToastAnimationConfig = ToastDefaults.Standard.animationConfig,
    deduplicationWindowMs: Long = ToastDefaults.Standard.deduplicationWindowMs,
    showRepeatCount: Boolean = ToastDefaults.Standard.showRepeatCount
): ToastStackState {
    val state = remember {
        ToastStackState(
            maxVisible = maxVisible,
            defaultPosition = defaultPosition,
            defaultDuration = defaultDuration,
            defaultSwipeDismiss = defaultSwipeDismiss,
            defaultAnimation = defaultAnimation,
            defaultAnimationConfig = defaultAnimationConfig,
            deduplicationWindowMs = deduplicationWindowMs,
            showRepeatCount = showRepeatCount
        )
    }

    // Cancel the internal coroutine scope when the composition that owns
    // this state is permanently disposed. This prevents orphaned timer
    // coroutines from keeping the state alive after the UI is gone.
    DisposableEffect(state) {
        onDispose { state.destroy() }
    }

    return state
}
