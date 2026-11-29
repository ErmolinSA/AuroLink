# Android Auto Input and Watchdog Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [x]`) syntax for tracking.

**Goal:** Prevent small car-screen touch jitter from becoming AA swipes and prevent the watchdog from restarting sessions when Android Auto intentionally stops sending video.

**Architecture:** Put touch-slop state and watchdog decisions in small pure-Kotlin classes tested on the JVM. Keep Android `MotionEvent`, `Presentation`, socket and protocol code as adapters at the existing integration points.

**Tech Stack:** Kotlin, Android SDK 34, JUnit 4, Gradle 8.9.

## Global Constraints

- Preserve the existing AA wire protocol and CarbitLink protocol behavior.
- Do not add runtime dependencies.
- Run `testDebugUnitTest`, `lintDebug`, and `assembleDebug` with Android Studio JBR 17.
- Do not claim real-car validation without a connected phone and head unit.

---

### Task 1: Touch-slop filter

**Files:**
- Create: `app/src/main/kotlin/dev/caraalink/video/AaTouchSlop.kt`
- Create: `app/src/test/kotlin/dev/caraalink/video/AaTouchSlopTest.kt`
- Modify: `app/src/main/kotlin/dev/caraalink/video/AaCarPresentation.kt`

**Interfaces:**
- Consumes: mapped AA content-space `Triple(x, y, pointerId)` values and AA actions DOWN=0, UP=1, MOVED=2.
- Produces: `AaTouchSlop.filter(points, actionIndex, action): List<Triple<Int, Int, Int>>`.

- [x] **Step 1: Write failing tests**

```kotlin
class AaTouchSlopTest {
    @Test fun `move below threshold stays at down position`() {
        val filter = AaTouchSlop(thresholdPx = 18.0)
        filter.filter(listOf(Triple(100, 100, 0)), 0, 0)
        assertEquals(listOf(Triple(100, 100, 0)), filter.filter(listOf(Triple(105, 103, 0)), 0, 2))
    }

    @Test fun `move beyond threshold is forwarded and pointer up clears state`() {
        val filter = AaTouchSlop(thresholdPx = 18.0)
        filter.filter(listOf(Triple(100, 100, 0)), 0, 0)
        assertEquals(listOf(Triple(120, 100, 0)), filter.filter(listOf(Triple(120, 100, 0)), 0, 2))
        filter.filter(listOf(Triple(120, 100, 0)), 0, 1)
        assertEquals(listOf(Triple(120, 100, 0)), filter.filter(listOf(Triple(120, 100, 0)), 0, 0))
    }

    @Test fun `second pointer down does not reset first pointer origin`() {
        val filter = AaTouchSlop(thresholdPx = 18.0)
        filter.filter(listOf(Triple(100, 100, 0)), 0, 0)
        filter.filter(listOf(Triple(100, 100, 0), Triple(300, 300, 1)), 1, 0)
        assertEquals(
            listOf(Triple(100, 100, 0), Triple(300, 300, 1)),
            filter.filter(listOf(Triple(105, 100, 0), Triple(300, 300, 1)), 0, 2),
        )
    }
}
```

- [x] **Step 2: Verify RED**

Run: `./gradlew testDebugUnitTest --tests dev.caraalink.video.AaTouchSlopTest --console=plain`
Expected: compilation failure because `AaTouchSlop` does not exist.

- [x] **Step 3: Add minimal implementation**

```kotlin
package dev.caraalink.video

import kotlin.math.hypot

internal class AaTouchSlop(private val thresholdPx: Double = 18.0) {
    private val downPositions = mutableMapOf<Int, Pair<Int, Int>>()
    private val dragging = mutableSetOf<Int>()

    fun filter(points: List<Triple<Int, Int, Int>>, actionIndex: Int, action: Int): List<Triple<Int, Int, Int>> {
        val result = points.mapIndexed { index, point ->
            val id = point.third
            if (action == 0 && index == actionIndex) {
                downPositions[id] = point.first to point.second
                dragging.remove(id)
                return@mapIndexed point
            }
            val down = downPositions[id] ?: (point.first to point.second)
            if (id !in dragging && hypot((point.first - down.first).toDouble(), (point.second - down.second).toDouble()) > thresholdPx) {
                dragging.add(id)
            }
            if (id in dragging) point else Triple(down.first, down.second, id)
        }
        if (action == 1 && actionIndex in points.indices) {
            val id = points[actionIndex].third
            downPositions.remove(id)
            dragging.remove(id)
        }
        return result
    }
}
```

In `AaCarPresentation`, construct one filter per presentation and pass the already margin-mapped points through it before `onTouch`; map `ACTION_CANCEL` to UP so no pointer remains pressed.

- [x] **Step 4: Verify GREEN and regression tests**

Run: `./gradlew testDebugUnitTest --console=plain`
Expected: all JVM tests pass.

- [x] **Step 5: Review the diff**

Run: `git diff --check && git diff -- app/src/main/kotlin/dev/caraalink/video app/src/test/kotlin/dev/caraalink/video`
Expected: no whitespace errors; no protocol changes.

---

### Task 2: Focus-aware AA watchdog

**Files:**
- Create: `app/src/main/kotlin/dev/caraalink/aa/AaWatchdogPolicy.kt`
- Create: `app/src/test/kotlin/dev/caraalink/aa/AaWatchdogPolicyTest.kt`
- Modify: `app/src/main/kotlin/dev/caraalink/aa/AaSessionProbe.kt`
- Modify: `app/src/main/kotlin/dev/caraalink/link/CarSession.kt`

**Interfaces:**
- Consumes: AA `VideoFocusRequest.focus_mode` and the existing probe/video timestamps.
- Produces: `AaWatchdogPolicy.shouldRestart(...)` and `AaSessionProbe.videoFocusMode`.

- [x] **Step 1: Write failing tests**

```kotlin
class AaWatchdogPolicyTest {
    @Test fun `native focus pause is not a stalled stream`() {
        assertFalse(AaWatchdogPolicy.shouldRestart(true, true, 2, 120_000L, 60_000L, 10_000L))
    }

    @Test fun `reconnect backoff is not a stalled stream`() {
        assertFalse(AaWatchdogPolicy.shouldRestart(true, false, 1, 120_000L, 60_000L, 10_000L))
    }

    @Test fun `projected stream stalls use stream threshold`() {
        assertTrue(AaWatchdogPolicy.shouldRestart(true, true, 1, 10_001L, 60_000L, 10_000L))
    }

    @Test fun `startup uses startup threshold`() {
        assertFalse(AaWatchdogPolicy.shouldRestart(false, true, 1, 10_001L, 60_000L, 10_000L))
        assertTrue(AaWatchdogPolicy.shouldRestart(false, true, 1, 60_001L, 60_000L, 10_000L))
    }
}
```

- [x] **Step 2: Verify RED**

Run: `./gradlew testDebugUnitTest --tests dev.caraalink.aa.AaWatchdogPolicyTest --console=plain`
Expected: compilation failure because `AaWatchdogPolicy` does not exist.

- [x] **Step 3: Add minimal implementation and wire protocol state**

```kotlin
package dev.caraalink.aa

internal object AaWatchdogPolicy {
    fun shouldRestart(
        hasReceivedVideo: Boolean,
        isConnectionActive: Boolean,
        videoFocusMode: Int,
        staleMs: Long,
        startupThresholdMs: Long,
        stallThresholdMs: Long,
    ): Boolean {
        if (!isConnectionActive || videoFocusMode == 2) return false
        val threshold = if (hasReceivedVideo) stallThresholdMs else startupThresholdMs
        return staleMs > threshold
    }
}
```

Add `@Volatile var videoFocusMode = 1` with a private setter to `AaSessionProbe`. In the existing `MSG_MEDIA_VIDEO_FOCUS_REQUEST` branch, assign the negotiated mode before replying. When mode changes from NATIVE=2 to a video-producing mode, refresh `lastVideoFrameAt` to grant a fresh startup/stall window. In `CarSession.aaWatchdogTick`, replace the independent active/startup/stall conditions with one policy call, retaining the current logs, counters, delays and backoff.

- [x] **Step 4: Verify GREEN and regression tests**

Run: `./gradlew testDebugUnitTest --console=plain`
Expected: all JVM tests pass.

- [x] **Step 5: Run Android checks**

Run: `./gradlew lintDebug assembleDebug --console=plain`
Expected: lint and APK assembly succeed.

- [x] **Step 6: Review the final package**

Run: `git diff --check && git status --short`
Expected: only planned source/test/plan files and normal ignored build outputs; no commit or push without the user's explicit request.
