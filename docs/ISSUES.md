# Known Issues

Lightweight bug tracker for this repo (no GitHub issues / `gh` CLI configured yet — see
[docs/README.md](README.md) for the project spec this tracks against).

---

## OPEN-1 — Lock screen stays on / heats up / triggers pocket PIN lockouts

**Reported:** 2026-08-18
**Severity:** High — causes real lockouts ("too many incorrect attempts, try again later") and
device heat, not just a visual bug.

### Symptom

- The custom lock screen (`LockScreenActivity`) sometimes stays on well past the configured screen
  inactivity timeout while the phone is in a pocket, and the phone gets noticeably warm.
- On pulling the phone out, the system reports too many incorrect PIN attempts and imposes a
  lockout, even though the user made no deliberate unlock attempt.

### Likely root cause (from code inspection, not yet confirmed on device)

`LockScreenActivity` (`lockscreen/src/main/java/.../LockScreenActivity.kt`) draws a full-screen,
edge-to-edge `Box` over the entire keyguard and attaches
`detectVerticalDragGestures` to it with `UNLOCK_DRAG_THRESHOLD = -18f` — a very small movement
threshold — calling `requestUnlock()` (`KeyguardManager.requestDismissKeyguard`) on almost any
upward finger motion.

There is no proximity-sensor guard anywhere in the module (`lockscreen/` has no
`SENSOR_PROXIMITY` reference at all) and no code suppresses touch handling while the phone is
plausibly in a pocket. Combined:

1. Fabric contact in a pocket generates small, repeated touch/drag events against the lock scene's
   full-screen gesture detector.
2. Each of those events counts as user activity to the OS, which resets the screen's inactivity
   timer — explaining "stays on regardless of the configured timeout" and the associated heat
   (an ExoPlayer-backed video scene is also actively decoding/rendering the whole time, see
   `core-canvas/.../VideoPlayers.kt`).
3. Some of those drags cross the `-18f` threshold and call `requestDismissKeyguard()`, which hands
   off to the *system's own* secure PIN/pattern prompt.
4. Further blind pocket touches then land on that system keypad as if the user were typing,
   registering as wrong PIN attempts — eventually tripping Android's own too-many-attempts
   lockout.

Nothing here is a wake lock or an explicit "keep screen on" flag (grepped the whole repo — no
`PowerManager`, `WakeLock`, `FLAG_KEEP_SCREEN_ON`, or `WAKE_LOCK` permission exists), so the fix is
about *not reacting to touches when the phone is plausibly pocketed*, not about power management
APIs.

### Fix direction

- Gate the unlock-swipe gesture (and ideally all touch handling) behind a proximity-sensor check:
  if the proximity sensor reports "near" (covered), ignore touch input on the lock scene.
- Consider a firmer drag threshold than `-18f` so incidental brushes don't count as swipes.
- Consider `LockScreenService` deferring/cancelling the shown lock activity, or the activity
  finishing itself, if the proximity sensor stays covered for a while after screen-on (pocket
  wake), rather than leaving a live gesture-sensitive video scene on screen.

### Status

**Fixed in code (2026-08-18) — not yet validated on device.** Scoped to `lockscreen/`; `core-canvas/`
needed no change.

**What was implemented**

1. **Proximity gate** — new `lockscreen/.../ProximityGuard.kt` exposes
   `rememberScreenCovered(): State<Boolean>`, backed by `SensorManager` / `Sensor.TYPE_PROXIMITY`.
   Registration is bound to window visibility with `LifecycleStartEffect` (listen on `onStart`,
   unregister on `onStop` or composition disposal), so no listener survives the per-wake recreation
   this `noHistory` Activity goes through.
   - "Near" is `value < min(sensor.maximumRange, 5cm)`, which reads correctly on both the binary
     sensors (0 = near, `maximumRange` = far) and the continuous ones.
   - The state **defaults to uncovered** and only ever moves to covered on a positive reading. A
     sensor cannot be polled synchronously, and not every device has one; starting covered would
     mean a missing or slow sensor could leave the lock screen refusing to unlock. Devices without
     a proximity sensor behave exactly as before.
2. **Touch suppression** — in `LockScreenActivity`, the unlock gesture is now a conditional modifier
   (`.then(if (covered) Modifier else Modifier.unlockSwipe(...))`). While covered the detector is
   *detached from the chain*, not merely filtered, so `detectVerticalDragGestures` never sees the
   events and an in-flight gesture is cancelled if the phone goes into a pocket mid-swipe.
3. **`UNLOCK_DRAG_THRESHOLD`: `-18f` → `-100f`, and now cumulative per gesture.** The units change
   matters more than the number. The old value was compared against a *single drag event's delta*,
   making it a velocity test in disguise — it fired on any one frame that moved 18px (easy for
   fabric contact), while a slow deliberate swipe on a 120Hz panel might never move that far within
   one frame. The threshold is now total travel accumulated across one gesture, reset on
   `onDragStart`. `requestUnlock()` also fires at most **once per gesture** now; previously every
   further event past the threshold fired another `requestDismissKeyguard` into the system prompt
   the first one had already raised.
4. **Video** — `SceneSurface` already accepted `playVideo`, which swaps live ExoPlayer bands for
   poster frames, so the Activity passes `playVideo = !covered`. Nothing is visible against a pocket
   lining, so a covered wake holds no decoder. Passing the live state rather than sampling once at
   create also covers the phone being pocketed *after* the scene is already up.
5. **`LockScreenService` — deliberately unchanged** (documented in `showLockScene`'s KDoc). Deferring
   the activity start on a proximity reading would put a second async signal inside a loop already
   racing the keyguard, and would have to answer what happens when the phone leaves the pocket after
   the retry window closes (the scene would never appear). The Activity self-checking handles both
   pocket-wake and pocketed-later with one mechanism.

**Caveat: this may not fully fix symptom (a), "screen stays on".** Suppressing app-side touch
handling reliably fixes the lockout chain (steps 3–4 of the root cause) and removes the video
decode. But the inactivity-timer reset in step 2 happens during OS input dispatch, *before* the
event reaches the app — an app cannot decline to have a touch on its window count as user activity.
If the screen still stays on in a pocket after this change, that part is a separate problem and the
remaining lever is the Activity finishing itself while covered, which was not done here because a
transient "near" reading (a hand passing over the sensor) would then dismiss the user's lock screen
mid-look.

**Still needs on-device testing** — per [§11](README.md#11-qa--device-testing-matrix), which lists
Samsung / Xiaomi / OnePlus / Pixel as the required hardware. Proximity behaviour is OEM-inconsistent
(reporting ranges, binary vs. continuous, debounce, and whether the sensor reports at all while the
screen is off), so none of the above is confirmed until it is walked on real devices:

- Pocket test on each OEM: screen-on in pocket, confirm no unlock prompt and no PIN lockout.
- Confirm the 5cm near-threshold reads as "near" through a pocket lining on each sensor.
- Confirm a deliberate swipe still unlocks on the *first* try on both 60Hz and 120Hz panels.
- Confirm the gesture on a device with no proximity sensor is unchanged.
- Watch whether the screen still stays on past the timeout in a pocket (the caveat above).

The `-100f` value was chosen by reasoning about frame deltas, **not** measured against a real swipe
versus a light brush — that comparison needs hardware. `100px` is ~8mm on a typical modern panel;
if it feels off across the §11 matrix, the follow-up is expressing it in `dp` rather than raw pixels
so it is consistent across densities.

### On-device verification (2026-08-18, Nothing Phone, Android 16 / API 37)

Walked on one device via adb. What is now confirmed rather than reasoned:

- The custom lock screen appears on wake and plays its video scene.
- A 40px flick does **not** unlock; a ~900px deliberate swipe raises the system bouncer
  (`mCurrentFocus=AlternateBouncerView`, the under-display fingerprint prompt). The handoff to the
  OS is unchanged.
- `dumpsys sensorservice` lists `...lockscreen.ProximityGuardKt` as a client with matched
  register/unregister pairs across Activity recreation — no listener leak.
- This device's sensor (`GLS6851C`, goodix) reports exactly `0.00` near / `5.00` far with
  `maximumRange` 5.0, so `value < min(maximumRange, 5cm)` classifies it correctly. That is one
  sensor, and the binary-at-exactly-maximumRange shape is the easy case.

Still unverified, and still the point of the fix: **actual pocket behaviour.** Covering the sensor
cannot be simulated over adb on a physical device, so the checklist above stands — in particular
whether a pocket lining reads as "near" at all, and whether the screen still stays on past the
timeout (the caveat above). One tester, one OEM, one sensor is not the §11 matrix.

---

## OPEN-2 — Video wallpaper frozen on its first frame

**Reported:** 2026-08-18
**Severity:** High — the app's headline feature silently degrades to a static image.
**Status:** **Fixed 2026-08-18**, verified on device.

### Symptom

The live wallpaper showed a still frame instead of playing video. The same scene animated correctly
in the wallpaper picker's preview, which made it look like a scene-data or codec problem — it was
neither. Reported as "videos not working", alongside a separate, unrelated cause for the lock screen
not appearing (see *Diagnosis notes* below).

### Root cause

`GlWallpaperRenderer.setUpEgl()` called `eglMakeCurrent` exactly once, at `initialise()` time, and
no other entry point rebound the context.

**An `EGLContext` is current per-thread, not per-object.** A `WallpaperService` can have several
engines alive in one process — the picker's live preview alongside the real wallpaper, and home
alongside lock — and they all run on the *same* main-thread Looper, each with its own renderer and
its own context. So whichever engine initialised last left *its* context current on that thread, and
every earlier engine's subsequent GL call then ran against a foreign context.

`SurfaceTexture.updateTexImage()` is the call that fails loudly about it:

```
W LayerLockGl: GL draw failed
java.lang.IllegalStateException: Unable to update texture contents
    at android.graphics.SurfaceTexture.updateTexImage(SurfaceTexture.java:318)
    at ...GlWallpaperRenderer.drawFrame(GlWallpaperRenderer.kt:164)
```

thrown once per frame, caught by `drawFrame`'s `runCatching`, leaving the last successfully drawn
frame on screen forever. The preview looked fine precisely *because* it was alone when it started.

`release()`'s own comment already noted that at least two engines are alive at once; the
consequence for context currency was the part that had been missed.

### Fix

A `makeCurrent()` helper in `GlWallpaperRenderer`, called at the top of `drawFrame()` and
`setOverlay()` — every entry point that touches GL. This also makes `release()`'s unbinding of the
thread's context self-healing, since the next engine to draw rebinds itself first.

Verified on device: four successive home-screen captures now hash differently (video advancing) and
`GL draw failed` no longer appears in logcat.

### Diagnosis notes

Two things reported together as one bug turned out to be independent, and neither was caused by the
OPEN-1 work — the build under test predated it:

- **Wallpaper frozen** — the GL context bug above.
- **Custom lock screen absent** — `lockScreenEnabled` was simply `false` in `files/datastore/
  settings.json`. A fresh install earlier that day had reset it, along with `POST_NOTIFICATIONS`
  and the notification-listener grant.

Worth keeping in mind for future reports: **force-stopping the app makes Android revert the live
wallpaper to the stock `ImageWallpaper`**, and it does not come back on its own. So any process
death — an OEM battery killer, a crash, a reinstall — presents to the user as "my video wallpaper
turned into a static image". That is indistinguishable from OPEN-2 at a glance and worth ruling out
with `dumpsys wallpaper | grep mWallpaperComponent` before debugging the renderer.

---

## OPEN-3 — Muted video still decodes audio and streams silence

**Reported:** 2026-10-21
**Severity:** Medium — nothing visible or audible, but it is continuous work for as long as a video
scene is on screen, and heat is already a reported symptom (OPEN-1).
**Status:** **Fixed 2026-10-21**, verified on device.

### Symptom

None the user can see or hear. Found on device while checking a reinstall: with a video wallpaper on
the home screen, `dumpsys audio` showed the app holding a *started* `AudioTrack` (`USAGE_MEDIA`,
44.1kHz stereo), `dumpsys media.audio_flinger` showed it writing silence (`-inf` level), and
`dumpsys media.resource_manager` listed a software audio decoder next to the video one.

### Root cause

Every player muted itself with `volume = 0f` — the wallpaper unconditionally, and `SceneSurface` for
any band with `muted = true`, which is the schema default and nothing in the UI changes. Volume only
scales the output: ExoPlayer still selects the clip's audio track, decodes it, and keeps an
`AudioTrack` running. On a wallpaper, that is the whole time the home screen is visible.

### Fix

`VideoPlayers.build` takes `withAudio` (default `false`) and, without it, disables
`C.TRACK_TYPE_AUDIO` in the player's track selection parameters, so no audio renderer is enabled and
no decoder or `AudioTrack` is ever created. The wallpaper builds without audio; `SceneSurface` asks
for audio only for unmuted bands, and now keys its `remember` on `muted` too, since audio is fixed
when the player is built.

Verified on device (Nothing Phone 3, Android 17): after the update no `AudioPlaybackConfiguration`
exists for the app's uid/pid, the only live codec is `c2.qti.avc.decoder`, and successive home-screen
captures still hash differently (video advancing).

---

## OPEN-4 — After face unlock: no status bar, and recents / quick-switch stop working

**Reported:** 2026-10-21 (began after the Nothing OS update to Android 17)
**Severity:** High — breaks basic navigation across the whole phone, not just this app.
**Status:** **Open — accepted, OS-side.** The stale-instance cause below is fixed, but the user
reproduced the symptom again with that fix installed (2 of 4 face unlocks). The remaining trigger is
in SystemUI — see *Second cause* at the end of this entry. Decision (2026-10-21): keep the occluding
lock scene and face unlock as they are; the stuck state clears on the next lock/unlock. Not reported
to Nothing.

### Symptom

Often after waking and face-unlocking: the status bar (time, icons) is missing; apps still open, but
swipe-up-and-hold goes straight home instead of showing recents, and swiping along the gesture bar
does not switch apps. Locking and waking again sometimes takes a few tries to recover.

### Root cause

`LockScreenActivity` relied on `noHistory` to be recreated on every wake. `noHistory` only finishes
an Activity the user *navigates away from*; a stop caused by the screen going to sleep is not that,
so the instance survives as the top task. The `events` log from a face-unlock wake shows the rest:

```
21:51:24.535 wm_stop_activity      LockScreenActivity            (screen off — stopped, not finished)
21:51:24.937 wm_set_keyguard_shown [0,…]                         (face unlock: keyguard gone)
21:51:24.954 wm_set_keyguard_occluded [1,…]                      (reported as occluding anyway)
21:51:25.061 wm_resume_activity    LockScreenActivity            (resumed over the unlocked device)
```

A full-screen (`Theme.Material.NoActionBar.Fullscreen`) `showWhenLocked` window over an unlocked
device hides the status bar, and SystemUI treats it as occluding the keyguard — the state in which
the launcher routes swipe-up to its locked-mode handler (home only, no recents or quick-switch). On
the same device a stale instance was seen sitting stopped behind the unlocked phone for 12 minutes,
and was even recreated by the window manager after an app update. The service's own start can also
race a fast face unlock and land the Activity after the keyguard is already gone.

### Fix

`LockScreenActivity` now finishes itself on `ACTION_SCREEN_OFF`, on `ACTION_USER_PRESENT` (unlocked by
any route), and in `onStart` if `isKeyguardLocked` is already false. `LockScreenService` is unchanged;
it already creates a fresh instance on every wake that finds the keyguard locked.

Verified on device: across sleep/wake cycles each screen-off logs `wm_finish_activity … app-request`
followed by `wm_set_keyguard_occluded [0,…]`, and each wake creates a new instance over the locked
keyguard.

### Second cause — SystemUI never leaves the `occluded` scene (not fixable in-app)

Captured in the broken state with the fix above installed. No `LockScreenActivity` was alive, and the
window manager reported `KeyguardShowing=false Occluded=false` — but SystemUI disagreed:

```
SceneFramework currentScene=occluded
KeyguardViewMediator mShowing=true mHiding=true mHideAnimationRun=true
KeyguardStateController notifyKeyguardState showing=false occluded=true
```

Sequence on the stuck unlock (22:05:31–33):

```
31.793 SceneFramework  Scene transition idle on: occluded          (lock scene up — expected)
32.227 KeyguardViewMediator  keyguardDone → handleHide
32.227 DeviceUnlockedInteractor  unlocking due to "FaceWithBypassOrUnlockIntent"
32.228 SceneFramework  back stack: [gone], reason: unlocked on other scene
33.360 KeyguardService setOccluded(false)   … repeated to 40.176, scene never changes
```

Face unlock completing *while a `showWhenLocked` Activity occludes the keyguard* leaves the new
scene-container SystemUI (Nothing OS on Android 17) waiting on an exit animation that never runs; it
ignores every later `setOccluded(false)` and stays in `occluded` until the device next sleeps. Two of
four face unlocks in the same session hit it, so it is a race inside SystemUI. Nothing the
Activity does after the unlock can reach that state — the only lever is not occluding the keyguard
at the moment it unlocks.

### Fix for the second cause (2026-10-21) — built, not yet tested on device

The unlock swipe no longer calls `requestDismissKeyguard`. `LockScreenActivity.revealSystemLockScreen`
just finishes, revealing the system lock screen, which then does all of the unlocking with nothing in
front of it. Without a pending dismiss request this window also never registers an unlock intent of
its own, so with face-unlock bypass off a face recognised behind it authenticates but does not
dismiss the keyguard while it is occluded. Chosen by the user over moving the lock scene into the
lock-screen wallpaper, to keep LayerLock's own clock and widgets.

Accepted cost: after face recognition, opening the phone takes LayerLock's swipe plus the system
lock screen's own swipe.

Still exposed: face-unlock **bypass** ("skip lock screen") dismisses on recognition alone, so with it
on, an unlock can still complete behind the lock scene. It was off on the test device.

To test on device:

- Wake, let face recognise, swipe up on the lock scene → system lock screen shows → swipe → home with
  status bar, recents and quick-switch working. Repeat ~10 times; check SystemUI's `currentScene`
  reaches `gone` each time.
- Same, swiping before face has recognised (system lock screen should still unlock by face).
- Fingerprint and PIN paths from the revealed system lock screen.

**Tested 2026-10-21 — does not prevent it.** Face unlock still fires while the lock scene occludes
the keyguard, whatever the bypass setting and with no dismiss request from the app (4/4 attempts,
~15ms from match to `keyguardGoingAway`). A follow-up build that keeps the scene up after the unlock
(`stayAfterUnlock`, dropping `showWhenLocked`) got stuck again on the first try:

```
23:00:20.621 FaceManager  onAuthenticationSucceeded
23:00:20.636 WindowManagerShell  start keyguard going-away transition {t=TO_BACK r=[] c=[]}
23:00:20.639 KeyguardService  Finish IRemoteAnimationRunner.
23:00:20.664 KeyguardViewMediator  Keyguard exit without a corresponding app to show.
             → SceneFramework currentScene=occluded until the next sleep
```

The whole failure happens inside SystemUI within ~40ms of the face match, with no app code in
between. Conclusion: **any** Activity occluding the keyguard when face unlock completes can trigger
it on this OS build; no lifecycle handling inside an occluding Activity avoids it.

**Exact trigger — timing, not app behaviour.** Across all eight face unlocks captured on 2026-10-21
with the lock scene up, the outcome is decided by where SystemUI's `lockscreen → occluded` scene
transition (~0.7s, starting ~0.3s after wake) is when the face matches:

| Face match vs. occlusion | Runs | SystemUI |
|---|---|---|
| During the transition (0.3–0.5s after the scene appears) | 22:04:58, 22:05:24, 22:48:59, 22:49:11, 22:50:16 | scene → `gone` directly |
| After `Scene transition idle on: occluded` (1.1–1.5s) | 22:05:04, 22:05:32, 23:00:20 | `back stack: [gone], reason: unlocked on other scene`, then stuck |

In the stuck runs the later unocclusion signals are identical to the working ones
(`OccludedFromWm(isOccluded=false)`, `ShowWhenLockedActivityInfoModel isOnTop=true → false`,
`occlusionState NONE`), yet the scene never leaves `occluded` until the next sleep. What the app does
after the unlock — finish within 12ms, or stay up — makes no difference.

Ruled out as workarounds: having the scene already on top at wake (face auth still ran on the
21:51:12 and 21:51:18 wakes, where a stale instance was already occluding); Nothing OS has no setting
to stop face auth starting on wake (`face_unlock_*` keys are only dismiss/attention/mask). Fingerprint
also keeps listening while occluded (`KeyguardFingerprintListenModel listening=true occluded=true`),
but only fires on a deliberate press, unlike face.

Side note from the same session: the screen not timing out after the unlock was the device's
"Stay awake while charging" developer option (`mStayOn=true`) with the test cable attached, not the
app — `Wake Locks: size=0`, `mHoldScreenWindow=null`, and the system dimmed on schedule.
