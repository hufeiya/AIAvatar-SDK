<p align="center">
  <img src="docs/images/logo.png" width="180" alt="AIAvatar SDK" /><br/>
  <a href="README.md">简体中文</a> | English
</p>

# AIAvatar-SDK

[![License](https://img.shields.io/badge/License-Apache%202.0-blue.svg)](https://opensource.org/licenses/Apache-2.0)
[![Maven Central](https://img.shields.io/maven-central/v/io.github.hufeiya/corelib.svg?label=Maven%20Central&color=orange)](https://central.sonatype.com/artifact/io.github.hufeiya/corelib)
[![Platform](https://img.shields.io/badge/Platform-Android%2010%2B%20%2F%20API%2029%2B-green.svg?logo=android)](https://developer.android.com)
[![GitHub release](https://img.shields.io/github/v/release/hufeiya/AIAvatar-SDK?logo=github)](https://github.com/hufeiya/AIAvatar-SDK/releases)

An open-source Android 3D avatar SDK: **Filament PBR / MToon rendering + a fully client-side AI conversation stack (LLM / TTS connecting directly to OpenAI-compatible APIs) + on-device lip sync / expressions / micro-motions** — no self-hosted server. Speech synthesis, lip sync, emotional expression, gaze, breathing, and blinking all run on the device. The avatar can walk around a 3D scene, sit down, and use props; several avatars can share a stage and talk to each other; and the same SDK also runs inside a PICO 4 headset.

> **v1.4 / SDK 0.1.6**: the renderer moves to Filament 1.81. New in this release: the PICO 4 XR app, 3D scenes with physical collision, the prop & activity system, multi-avatar stages (roundtable / talk show / debate), SillyTavern world-book support, and the Companion app. Full history on [GitHub Releases](https://github.com/hufeiya/AIAvatar-SDK/releases).

| | |
|---|---|
| Rendering | Filament 1.81 (realistic PBR + MToon toon shading, auto-selected per model), VRM / GLB models, spring-bone physics, IBL environment lighting, 360° skyboxes, GPU-particle VFX, multi-shot camera work |
| Body | 3D scenes, free locomotion, physics collision (no clipping / stairs / pathfinding), sit & lie poses, props & accessories, gamepad control |
| Conversation pipeline | Streaming LLM → smart sentence splitting → concurrent TTS → sequential playback → fully on-device lip sync / expressions; turn engines for multi-avatar roundtables, talk shows, and debates |
| Multimodal inline tags | `<emo:happy>` expressions, `<act:aj_waving_gesture>` motions (VRMA), `<move:reading_seat>` walking — emitted by the LLM in a single stream; plus 20+ native tools the model can call (movement / furniture interaction / props / VFX / memory / device) |
| Voice | TTS: Edge-TTS (**free, no key**) / OpenAI-compatible / Volcano Engine / Alibaba Bailian; ASR: built-in system recognizer (no key) / OpenAI-compatible / Bailian; LLM: any OpenAI-compatible endpoint |
| Other | SillyTavern character cards & world books, long-term memory, bilingual zh / en, skill framework (Rock-Paper-Scissors / Look Over Here / Mimic Me), PICO 4 XR |

## Feature Highlights

| Spring Bones | Human-like Micro-motions | 52 Expressions |
|:---:|:---:|:---:|
| <img width="240" height="533" alt="Image" src="https://github.com/user-attachments/assets/0e0f838b-524c-41eb-adff-7aa9f356ea2d" /><br>**Spring-bone physics**<br>Hair, clothes, and accessories sway in real time with movement; dragging the body or breathing ripples everything together | <img width="240" height="533" alt="Image" src="https://github.com/user-attachments/assets/0f13976f-6beb-4df7-8e38-0dfe1078bdad" /><br>**Human-like micro-motions**<br>Breathing (faster while speaking), eye saccades, gaze at the lens, natural blinking, and lip sync — all driven on-device | <img width="240" height="533" alt="Image" src="https://github.com/user-attachments/assets/37ce0d3a-7c97-4b2f-aae4-f31b8ead3db5" /><br>**52-expression driving**<br>ARKit 52 blendshapes + VRM preset emotions, emitted inline by the LLM via `<emo:>`, with automatic fallback when morph targets are missing |
| <img width="240" height="533" alt="Image" src="https://github.com/user-attachments/assets/6a684307-00a4-42f6-b4b2-59f9a1d9a6b7" /><br>**Character card import**<br>SillyTavern V1 / V2 / V3 PNG cards work with one tap; 18 preset characters built in, with overridable persona and prompts | <img width="240" height="533" alt="Image" src="https://github.com/user-attachments/assets/0913f847-b61f-4b84-852e-9183d57ca0e9" />**Avatar skills**<br>Rock-Paper-Scissors (local hand play + vision / MediaPipe judging), Look Over Here (head-turn reaction game), Mimic Me (mirror your motion via the camera); the framework is extensible | <img width="240" height="533" alt="Image" src="https://github.com/user-attachments/assets/b487b97f-927e-45cb-a97c-06c0cf19e479" /><br>**Multi-shot camera**<br>Preset shots — close-up, medium, full, long — transition smoothly; a follow mode tracks the avatar while walking, and gestures let you look around freely |

> Note: The commercial models shown in the GIFs are for demonstration only and are not bundled with the project due to copyright restrictions — you can import your own VRM model instead.
>
> Two demo features are temporarily offline because the experience wasn't good enough: **real-time cinematic camera** (automatic shot switching from LLM `<cam:>` tags) and **autonomous walking**. The code is still there behind `FeatureFlags` and can be switched back on at any time. The SDK-side `<cam:>` capability is unaffected (`ChatConfig.enableLlmCamera` defaults to true), and walking driven by a gamepad or natural-language commands keeps working.

**More features**

#### Conversation & memory

- **Fully client-side conversation pipeline**: streaming LLM → smart sentence splitting → concurrent TTS → sequential playback, with no self-hosted server
- **Free voice out of the box**: Edge-TTS (no key) + built-in system ASR (no key) — voice chat works without entering a single API key
- **Built-in provider directory**: switch among SiliconFlow / Volcano Engine / OpenRouter / DeepSeek / Alibaba Bailian in one tap (the model dropdown fetches the live `/models` catalog and tags vision models), or override with any OpenAI-compatible `baseUrl`; Volcano TTS ships with 91 Chinese voices
- **Multimodal inline tags**: `<emo:happy>` expressions, `<act:aj_waving_gesture>` motions (340+ VRMA animations built in), `<move:reading_seat>` walking, `<cam:close_up>` camera shots — all emitted by the LLM in a single stream
- **Native tool calling**: the model can call 20+ tools directly — walking (`move_to`), furniture interaction (`interact_with` / `stand_up`), activities (`start_activity`), accessories (`wear_accessory`), VFX (`play_effect`), memory (`remember` / `recall` / `forget`), and device capabilities (flashlight, haptics, camera, ambience, …); endpoints without tool support degrade automatically
- **Full SillyTavern character-card support**: V1 / V2 / V3 PNG / JSON cards, world books (both embedded `character_book` and ST World Info JSON, injected on keyword matches), alternate greetings and example dialogs, jsonl chat-log import/export, Markdown chat bubbles
- **Long-term memory & relationships**: facts from the conversation are distilled into a memory store (vector retrieval, falling back to keywords without an embedding service), shared across contexts; an optional relationship layer tracks affection, anniversaries, and pet names
- **Rolling history summaries**: earlier dialogue beyond the context window is summarized into a recap, so long conversations keep their plot
- **Persistent chat history**: Room storage, multi-context management, and automatic replay of character cards across session rebuilds
- **Three voice input modes**: push-to-talk / continuous listening (VAD auto-splitting) / system ASR
- **Video-call mode**: camera gaze (look at the lens / follow your face), expression mirroring, and motion mimicry
- **Bilingual zh / en**: prompts, default voices, and UI strings fully localized

#### Avatar & scenes

- **3D scenes & furniture interaction**: six 3D scenes built in, walls cut away automatically so they never block the camera; the avatar can walk up to furniture and sit, lie down, or stand up
- **Free locomotion**: gait-driven real displacement (no foot sliding) with natural acceleration and deceleration on start, stop, and turns; running, strafing, and multi-leg paths through walk anchors
- **Physics collision**: a lightweight in-house CharacterController — no clipping through walls or furniture, climbs stairs, path-finds around obstacles, and keeps multiple avatars from overlapping
- **Props & activities**: a catalog of 52 activities plus 47 CC0 props (everyday, instruments, festival, ancient-Chinese), with props appearing and disappearing in sync with animations
- **VFX**: 12 built-in GPU-particle presets (snow, rain, fire, petals, confetti, stage lights, shield, magic circle, …), anchored to a world point or a bone
- **Gamepad control**: left stick to walk, right stick to look; AI commands share the same analog channel, and touching the stick takes over instantly
- **Multiple avatars on one screen**: N VRM avatars rendered in one scene with independent conversations, taking turns under a roundtable director and looking at each other
- **Import external VRM models**: pick a file and swap characters instantly, or load raw bytes directly; the expression catalog refreshes automatically and conversation contexts rotate per model
- **MToon toon shading**: MToon materials (VRM 0.x / 1.0) automatically render through the cel-shaded pipeline (two-tone shading + outlines + matcap + rim light), pixel-aligned with the three-vrm reference; non-MToon materials of the same model keep their PBR look, and the mode can be switched manually
- **Bright rendering out of the box**: built-in IBL environment lighting with zero assets; dual entry points for Compose (`AvatarView`) and classic View (`AvatarSurfaceView`)

Valid inline tags come from the current runtime capability catalog; the action above is an example. Every LLM request, including tool continuations, carries the full persona and current protocol. History replay removes unknown, malformed and stale control tags while retaining raw records for diagnostics. See the [reliability plan (Chinese)](docs/inline-tag-reliability.md).

## MToon Toon Shading

Beyond realistic PBR, the SDK ships VRM-standard MToon toon rendering: cel-shaded two-tone diffuse, inverted-hull outlines, matcap, rim light, all three transparency modes (OPAQUE / MASK / BLEND), and per-texture UV transforms — for both VRM 0.x and VRM 1.0. The render mode is auto-detected from the model's materials: models carrying MToon materials render through the toon pipeline, while pure PBR models are untouched; you can also set it manually via `AvatarRenderSettings.renderMode` (switching reloads the model).

The MToon shaders are ported from three-vrm's implementation as the baseline and were verified pixel-by-pixel against three.js + @pixiv/three-vrm v3.5.1 reference renders across multiple models:

**VRM 1.0 baseline model — overall RMSE 0.53 / 255, pixel-level match**

<img width="3080" height="1024" alt="Image" src="https://github.com/user-attachments/assets/fe6e0deb-1cc3-4c2c-ace7-5bf008abf034" />

**VRM 0.x model (transparency + world-space outline + outline width mask) — RMSE 6.60 / 255, differences confined to fine hair strands**

<img width="3080" height="1024" alt="Image" src="https://github.com/user-attachments/assets/37d55f7d-d3d0-47f0-b8db-44c04eabbedc" />

> Each strip, left to right: three.js + three-vrm reference render ｜ Filament MToon render ｜ difference heatmap. The models shown are for verification only and are not distributed with the SDK.

## 3D Scenes and an Embodied Avatar: Walking, Collision, Props

The avatar doesn't just stand in front of the camera. The SDK lets her walk around a room, sit down at furniture, and pick up props — all exposed as public `AvatarController` API and, on top of that, as native tools the LLM can call:

| Capability | What it does | SDK entry points |
|---|---|---|
| 3D scenes | GLB scenes render alongside the model; optional same-name sidecars describe placement and walkable bounds (`.meta.json`), walk anchors (`.anchors.json`), wall cutaway groups (`.cutaway.json`, hidden automatically when they block the camera), and colliders (`.colliders.json`) | `loadScene(assetPath, placement, colliders)` |
| Free locomotion | Gait-driven real displacement with smooth acceleration through starts, stops, and turns; upper-body gestures can overlay while walking; running, strafing, multi-leg paths | `setWalkGait` · `startWalk` / `stopWalk` · `walkFinished` |
| Physics collision | A lightweight in-house CharacterController: no clipping, wall sliding, stair stepping, grid pathfinding, multi-avatar separation | `SceneCollidersSpec` · `setSceneCollisionEnabled` · `getCollisionField` |
| Sit & lie poses | Walk to furniture and sit, lie down, or stand up, with transition clips and facing alignment | `applyContactPose(ContactPoseRequest)` · `clearContactPose()` |
| Props & accessories | GLBs attach to bones or sit in the world, appearing and disappearing with animations (a phone shows up in hand when the "phone" animation plays) | `attachAccessory(AccessorySpec)` · `bindAccessoryToAnimation` |
| VFX | GPU particle systems and stage lights, 12 built-in presets, anchored to a world point or a bone | `playVfx(VfxPresets.snow)` · `stopVfx(id)` |
| Gamepad / sticks | Left stick walks, right stick orbits and zooms; AI commands and the gamepad share one analog channel | `setDriveAxis` · `setLookAxis` · `setDriveRun` · `clearDrive` |

The scene sidecar JSON is parsed by the demo's `SceneMetaParser`; the SDK receives the parsed `ScenePlacement` / `SceneCollidersSpec`, so you can reuse the same file format or generate the objects yourself.

The demo ships with six 3D scenes — three bedrooms (Forest Reverie, Starlit Tide, Peachveil Sanctuary), a talk-show stage, and a debate hall, all modelled in Blender, plus the original home scene — along with a catalog of 52 activities (reading in the chair, strumming a guitar, holding an umbrella in the rain, practicing with a sword… across everyday / work / play / social / sports / food / festival / fantasy categories) and 47 CC0 props. To the LLM these are simply tools — `move_to`, `interact_with`, `stand_up`, `start_activity`, `wear_accessory`, `play_effect` — so a request like "put the phone down and read for a while" turns into the matching tool call.

## Multiple Avatars on One Stage

At the rendering layer `AvatarStage` puts N VRM avatars in one Filament Scene, one `AvatarHandle` per actor. At the session layer each actor owns an independent `AvatarSession` (persona, provider, voice, context, and memory never mix), and `RoundtableSession` decides who a message is for:

```kotlin
val stage = rememberAvatarStage()
AvatarStageView(modifier = Modifier.fillMaxSize(), stage = stage)

// Load actors only after stage.attached turns true (the engine is created with the view)
val alice = stage.loadAvatar(AvatarSpec(modelAssetPath = "vrms/alice.vrm", spawn = AvatarSpawn.LEFT))
val bob = stage.loadAvatar(AvatarSpec(modelAssetPath = "vrms/bob.vrm", spawn = AvatarSpawn.RIGHT))
alice.lookAt(bob)                         // look at each other
stage.setGroupShot(listOf(alice, bob))    // two-shot

val roundtable = RoundtableSession(
    scope = scope,
    slots = listOf(
        StageSlotSpec(id = "A", displayName = "Alice") to sessionA,   // one independent AvatarSession per slot
        StageSlotSpec(id = "B", displayName = "Bob") to sessionB,
    ),
)
roundtable.sendFromUser("@Alice How was your day?")   // an @ mention grants the floor; otherwise the default routing applies
roundtable.startRoundtable("Where to go this weekend") // open a topic: the director arbitrates the floor turn by turn
```

- **Human → avatar routing**: an `@name` mention grants the floor directly; otherwise the message goes to the default slot or the director
- **Roundtable conversations**: rule-based and LLM-based directors can be hot-swapped at runtime; turn limits, repetition detection, and an END guard don't rely on the model's discipline
- **Listening relay**: non-speakers look at the current speaker and return to the camera when the turn ends
- **Spatial staging**: optional opening walk-in, face-to-face conversation positions, two-shot framing

The demo turns this into three pages:

- **Multi-Avatar Stage** (`MultiAvatarActivity`) — a two-person roundtable chat plus a group dance show: a JSON show script drives solos, group choreography, walk-ins, MC lines, and background music, with natural-language song requests
- **Two-person talk show** (`TalkShowActivity`) — two hosts trade lead and reaction lines, pick topics from danmaku comments, likes, gifts, and follows, and perform on gifts. Mock danmaku plays back by default so it runs offline; a real live room needs [tools/talkshow-sidecar](tools/talkshow-sidecar) running on a PC to push events
- **4v4 debate** (`DebateActivity`) — a host plus four speakers per side across nine seats, seven stages from the opening statement to the closing summary, lines generated live by an LLM or read from fixed scripts, with automatic camera direction (voices need a Volcano Doubao speech key)

## PICO 4 XR (OpenXR)

`xrapp` is a standalone XR app: OpenXR color passthrough places a life-size avatar in your real room, rendered in stereo by Filament without Unity; conversation, lip sync, expressions, and walking share the same SDK as the phone. The core pipeline has been verified on a PICO 4 device.

- **Passthrough & stereo**: the projection layer sits on top of color video see-through, one Filament View per eye
- **Interaction**: grip + trigger aimed at the floor makes her walk over or re-places her, free dialog with no button press (on by default), hand-tracked wave greeting, subtitle panel, spatial audio, "come to me"
- **In-headset settings panel**: an interactive Android View panel with a built-in keyboard floating in space, with four tabs — Chat / Character / Motion & Expression / Settings — so AI provider, model, voice, character-card import and switching, world books, and context management all work while wearing the headset
- **Liveness & motion**: idle breathing, eye saccade, and blinking are individually adjustable; one-shot and looping actions, manual expressions
- **Architecture**: all of OpenXR is isolated in `:avatar-xr` (the Khronos official loader + a hand-written JNI layer, public class `OpenXrHost`); corelib only provides OpenXR-agnostic rendering seams (`XrStereoRenderer` / `XrAvatarMount`), leaving the phone path untouched

```bash
./gradlew :xrapp:assembleDebug                 # arm64-v8a only
adb install -r xrapp/build/outputs/apk/debug/xrapp-debug.apk
adb shell am start -n com.neethu.aiavatar_xr/.MainActivity
```

Requires a PICO 4 (PicoOS 5.9 or newer; verified on 5.13.7) in developer mode, and the headset must be worn at launch — the system only grants immersive focus while worn. Known limitations: the PICO 4 has no depth sensor, so real people and furniture don't occlude the avatar; voice barge-in isn't implemented yet; worn-experience items such as the wave gesture, spatial-audio feel, and free-dialog sensitivity are still being re-verified. See [docs/xr-openxr-feasibility.md (Chinese)](docs/xr-openxr-feasibility.md).

## Companion

`companion` is a standalone companion app built on the SDK's public API (its own package name and version line; `:app` remains the SDK demo) for SillyTavern players and AI-companion users — bring your character card to life: 3D, speaking, with lip sync and expressions, with cards, world books, chat logs, and API keys all your own.

- **Bring your assets**: import PNG / JSON character cards and world books, use a custom OpenAI-compatible endpoint, import and export SillyTavern jsonl chat logs
- **Per-card bindings**: each card remembers its own voice, model, and greeting, so switching cards swaps the whole persona
- **Relationship & memory**: affection, the day you met, pet names; a memory store you can browse, search, and clear
- **Group chat**: pick 2–4 cards for a roundtable on one stage, with @ mentions, open topic, and stop
- **Date mode**: one tap switches the lighting, VFX, and music for a different mood
- **Background greetings**: the avatar sends an occasional greeting notification (off by default; enable it in settings)

```bash
./gradlew :companion:assembleDebug      # output: companion/build/outputs/apk/debug/Companion-v<version>-debug.apk
adb shell am start -n com.neethu.companion/.CompanionActivity
```

## Architecture

```
Apps    :app                Demo: main screen + minimal integration sample + multi-avatar stage / debate / talk show
        :companion          Companion app, built only on the SDK's public API
        :xrapp              PICO 4 XR app
          │
          ├──────────────> :avatar-xr            OpenXR host (JNI + Khronos loader; used by :xrapp only)
          │
          ▼
Shared  :avatar-companion   Cross-platform business layer: AI config / card library / world-book library / use cases
          │                 (source-only module; used by :app and :xrapp)
          ▼
SDK     :avatar-orchestrator ★   Session orchestration: LLM stream / TTS pipeline / expression arbitration / skill framework
          │                        + AIAvatarSdk high-level facade + roundtable / talk-show / debate engines
          │                        + long-term memory / relationship state / tool registry / world books
          ├──> :avatar-ai-adapter ★   LlmAdapter / TtsAdapter / AsrAdapter interfaces and implementations
          │
          └──> :corelib ★            Filament rendering foundation: AvatarController
                                      + AvatarView (Compose) / AvatarSurfaceView (classic View)
                                      + AvatarStage (multi-avatar stage) / locomotion / collision / props / VFX
                                      + OpenXR-agnostic rendering seams

★ = published on Maven Central
```

Dependencies point downward only: the adapter layer knows nothing about rendering, corelib knows nothing about AI, and all of OpenXR stays inside `:avatar-xr`.

## Quick Start

### 0. Requirements

- Android Studio (AGP 8.13+ / Kotlin 2.4+), `minSdk 29`, `compileSdk 37`
- `:corelib` contains an NDK native build: for source integration, install the NDK and Gradle compiles it automatically (the Maven artifacts already ship the prebuilt binaries, so no NDK is needed)

### 1. Add the modules

**Option A: Maven dependencies (recommended)** — the three library modules are published on Maven Central:

```kotlin
// your app/build.gradle.kts
dependencies {
    implementation("io.github.hufeiya:corelib:0.1.6")                 // rendering foundation
    implementation("io.github.hufeiya:avatar-orchestrator:0.1.6")     // session orchestration (includes the AIAvatarSdk facade)
    // io.github.hufeiya:avatar-ai-adapter comes in automatically as a transitive dependency
}
```

**Option B: source integration** — copy the `corelib/`, `avatar-ai-adapter/`, and `avatar-orchestrator/` directories into your project (or add them as git submodules):

```kotlin
// settings.gradle.kts
include(":corelib", ":avatar-ai-adapter", ":avatar-orchestrator")

// your app/build.gradle.kts
dependencies {
    implementation(project(":corelib"))
    implementation(project(":avatar-orchestrator"))
}
```

> `:avatar-companion` (the cross-platform business layer) and `:avatar-xr` (the OpenXR host) are not published to Maven; include them from source if you need them.

### 2. Show the avatar in a few lines of code

```kotlin
class DemoActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val controller = rememberAvatarController()

            AvatarView(
                modifier = Modifier.fillMaxSize(),
                controller = controller,
                config = AvatarConfig(), // built-in default IBL lighting, zero assets needed
            )

            LaunchedEffect(Unit) {
                controller.loadModel("model.vrm") // put your own VRM model in assets/
            }
        }
    }
}
```

For classic View (non-Compose) projects, use `AvatarSurfaceView`:

```kotlin
val avatarView = AvatarSurfaceView(this)               // lifecycle auto-bound to the Activity
setContentView(avatarView)
avatarView.controller.loadModel("model.vrm")
```

Observe the model-loading state via `controller.state` (`Idle → Loading → Ready / Error`).

### 3. Make her speak (free — no keys needed)

```kotlin
val scope = rememberCoroutineScope()
val session = remember {
    AvatarSession(
        scope = scope,
        llm = null,                    // omit the LLM for a speech-only session
        tts = EdgeTtsAdapter(),        // Microsoft Edge read-aloud endpoint, free
        controller = controller,
    ).apply {
        ttsConfig = TtsConfig(
            model = "edge-readaloud",
            voice = "zh-CN-XiaoxiaoNeural",
            responseFormat = "mp3",
        )
    }
}

// Once the model is ready: start the lip-sync / expression / blinking / breathing drivers, then speak an opening line
LaunchedEffect(state) {
    if (state is AvatarState.Ready) {
        session.startFaceDriving()
        session.speak("<emo:happy>Hi there! Great to meet you.") // inline tags become expressions
    }
}
```

### 4. Start chatting (one API key)

**Option A: the `AIAvatarSdk` facade (recommended)** — adapter factories, config parsing, and session rebuilding are all wrapped up; one `configure` call and you're chatting:

```kotlin
val chat = AIAvatarSdk(scope, controller, applicationContext)

// Built-in directory of five providers (SiliconFlow / Volcano Engine / OpenRouter / DeepSeek / Alibaba Bailian); empty model/voice = provider defaults (defaults prefer vision models)
chat.configure(AIAvatarSdk.ChatConfig(apiKey = "sk-...", ttsEngine = TtsEngine.EDGE))

chat.send("What should we have for dinner tonight?")   // streaming LLM reply, spoken sentence by sentence
chat.interrupt()                                       // interrupt any time
```

Any change to the configuration (key / model / voice / language / context id…) automatically rebuilds the session on the next `configure`; for a custom OpenAI-compatible endpoint just pass a `baseUrl` override — model names are passed through as-is.

**Option B: assemble `AvatarSession` directly** (when you need finer control):

```kotlin
val session = remember {
    AvatarSession(
        scope = scope,
        llm = OpenAiCompatibleLlmAdapter(           // any OpenAI-compatible endpoint
            baseUrl = "https://api.siliconflow.cn/v1",
            apiKey = "sk-...",
        ),
        tts = EdgeTtsAdapter(),
        controller = controller,
    ).apply {
        ttsConfig = TtsConfig(model = "edge-readaloud", voice = "zh-CN-XiaoxiaoNeural", responseFormat = "mp3")
        llmConfig = LlmConfig(
            baseUrl = "https://api.siliconflow.cn/v1",
            apiKey = "sk-...",
            model = "Qwen/Qwen3.8-27B",
        )
    }
}

session.send("What should we have for dinner tonight?")  // streaming LLM reply, spoken sentence by sentence
session.interrupt()                                      // interrupt any time (LLM + TTS + playback all go silent instantly)
```

The full lifecycle of each user message is emitted through `session.events` (`SharedFlow<AvatarEvent>`): `SentenceQueued / SentenceStarted / EmotionChanged / TurnCompleted / TurnFailed…`

> For a complete runnable reference implementation, see [app/src/main/java/com/neethu/aiavatar_sdk/SimpleDemoActivity.kt](app/src/main/java/com/neethu/aiavatar_sdk/SimpleDemoActivity.kt) (~200 lines, importing only the SDK's public API).

## Assets

| Asset | Required | Notes |
|---|---|---|
| VRM / GLB model | ✅ | Put it in `assets/`, then `controller.loadModel("model.vrm")`; for local files use `loadModelFromFile()`, for raw bytes `loadModelBytes()` |
| IBL environment lighting (.ktx) | Optional | **A default IBL is built in** (`AvatarConfig()` works with zero assets); to customize, put a `.ktx` in `assets/` and pass `AvatarConfig(iblPath = …)`, or pass `AvatarConfig.IBL_NONE` to disable |
| 360° panorama skybox | Optional | An equirectangular panorama (JPG/PNG/WebP, aspect ≈ 2:1) in `assets/` becomes a 360° backdrop via `controller.setSkybox("skybox/beach.jpg")` (GPU-converted to a cubemap); `AvatarConfig(skyboxPath = …)` loads it at startup, `clearSkybox()` restores the solid color, `setSkyboxBrightness(f)` adjusts brightness (1.0 = matches the source image; the renderer auto-compensates the IBL-coupled attenuation) |
| 3D scene (.glb + sidecars) | Optional | Export a scene from Blender (or similar) into `assets/scene/`, then `controller.loadScene("scene/room.glb", placement, colliders)`; optional same-name sidecars: `.meta.json` (placement / walkable bounds / spawn), `.anchors.json` (walk anchors), `.cutaway.json` (wall cutaway), `.colliders.json` (colliders), `.interactions.json` (furniture interaction points) — see the demo's `SceneMetaParser` for parsing |
| Props (.glb) | Optional | `attachAccessory(AccessorySpec)` attaches to a bone or places into the world; the demo's mount specs live in `assets/accessories/accessory.json`, all CC0 |

Lip sync, blinking, breathing, and expression arbitration are driven automatically by the FaceDriver built into the session — no extra wiring needed. The 12 built-in VFX presets are defined in code (`VfxPresets`) and need no assets.

## API Quick Reference

**`AvatarController`** (rendering, corelib)

- Model: `loadModel / loadModelFromFile / loadModelBytes` · `state: StateFlow<AvatarState>` · `detectedRenderMode` (render mode auto-detected from the model's materials)
- Expressions & motion: `setExpression` · `loadVrmaAnimation / playVrmaAnimation / setVrmaIdleAnimation` · `setLookAtTarget` · `setMimicPose` · `setBreathEnabled`
- Scenes & walking: `loadScene(assetPath, placement, colliders)` · `setSkybox / setSkyboxYaw / setSkyboxBrightness / clearSkybox` (360° panorama backdrop; brightness multiplier 1.0 = matches the source image) · `setWalkGait` · `startWalk / stopWalk` · `walkFinished` · `setDriveAxis / setLookAxis` (analog stick input)
- Collision & poses: `setSceneCollisionEnabled` · `getCollisionField` · `applyContactPose / clearContactPose` (sit / lie / stand up)
- Props & VFX: `attachAccessory / detachAccessory / bindAccessoryToAnimation` · `playVfx / stopVfx`
- Camera & settings: `setCameraShot / clearCameraShot` · `orbitCamera / panCamera / zoomCamera / resetCamera` · `captureFrame` · `updateRenderSettings`

**Render entry points** (corelib)
`AvatarView(modifier, controller, config)` Compose · `AvatarSurfaceView(context, attrs, style, config, controller)` classic View (lifecycle auto-bound to Activity/Fragment; get the controller via the `controller` property)

**Multi-avatar stage** (corelib)
`AvatarStage`: `loadAvatar(AvatarSpec)` returns an `AvatarHandle` (animation / expression / walking / gaze API per actor) · `setCameraShot(shot, target)` / `setGroupShot` · `loadScene` · `loadProp` · `playVfx`; the entry points are `AvatarStageView` (Compose and classic View) and `rememberAvatarStage()`

**`AIAvatarSdk`** (high-level facade, orchestrator)
`configure(ChatConfig, modelReady)` assembles/rebuilds the session · `send(text, images)` · `speak(text)` · `interrupt()` · `events / phase` (current session events and phase) · `setCharacterCard(card)` (auto-replayed across rebuilds) · `setLorebook(book)` · `clearHistory()` · `close()`.
Main `ChatConfig` fields: `provider` (built-in directory: SILICONFLOW / VOLCANO / OPENROUTER / DEEPSEEK / BAILIAN, or a custom endpoint) · `baseUrl` (custom endpoint override) · `apiKey` · `llmModel` (empty = default) · `ttsEngine` (EDGE free / OPENAI_COMPATIBLE) · `ttsProvider / ttsApiKey / ttsModel / voice` · `lang` · `enableLlmCamera` / `enableLlmMove` · `contextId` (switch history segments) · `characterId` · `persona` · `historySummaryEnabled`.

**`AvatarSession`** (low-level session, orchestrator)
`send(text, images)` one LLM turn · `speak(text)` speech-only playback (no LLM) · `interrupt()` · `startFaceDriving()` · `setCharacterCard(card)` · `locomotionAnchors` (the `<move:>` vocabulary) · `actionCatalog` · `tools: ToolRegistry` (register native tools) · `memoryCoordinator` · `skills` · `events: SharedFlow<AvatarEvent>` (`SentenceStarted / EmotionChanged / ActionStarted / WalkArrived / ToolCallFinished / TurnCompleted / TurnFailed…`) · `phase: StateFlow<ConversationPhase>`

**Multi-avatar & show orchestration** (orchestrator)
`RoundtableSession` (multi-session routing + floor token + roundtable director) · `TalkShowEngine` (talk-show turn engine) · `DebateEngine` (debate match engine)

**Memory / cards / tools** (orchestrator)
`MemoryStore` / `RoomMemoryStore` · `MemoryCoordinator` · `RelationshipStore` · `CharacterCardParser` · `LorebookParser / LorebookMatcher` · `ToolRegistry` / `AgentToolCatalog`

**Adapters** (adapter)

- LLM: `OpenAiCompatibleLlmAdapter(baseUrl, key)` — any OpenAI-compatible endpoint
- TTS: `EdgeTtsAdapter()` free · `OpenAiCompatibleTtsAdapter(baseUrl, key)` SiliconFlow / OpenRouter etc. · `VolcanoEngineTtsAdapter(key)` Volcano seed-tts · `BailianTtsAdapter(key)` Alibaba Bailian
- ASR: `OpenAiCompatibleAsrAdapter(baseUrl, key)` · `BailianAsrAdapter(baseUrl, key)`
- Embeddings: `OpenAiCompatibleEmbeddingAdapter` (long-term memory retrieval, optional)

## Demo & Sample Apps

The demo APK contains five pages, switched from the drawer menu:

- **`MainActivity`** — the main screen, opening in the dream bedroom by default: voice input (push-to-talk / continuous listening / system ASR), video-call mode (camera gaze / motion mimicry / expression mirroring), skills (Rock-Paper-Scissors / Look Over Here / Mimic Me), scene switching and furniture interaction, props & activities, VFX, gamepad control (sitting, lying down, and using props are triggered through LLM tools), quality & render style (PBR / MToon) settings, character cards & world books, long-term memory, chat history
- **`SimpleDemoActivity`** — the minimal sample matching this README (~200 lines, importing only the SDK's public API)
- **`MultiAvatarActivity`** — multi-avatar stage: a two-person roundtable chat plus a group dance show
- **`DebateActivity`** — a 4v4 debate
- **`TalkShowActivity`** — a two-person talk-show live stream

```bash
./gradlew :app:assembleDebug      # output: app/build/outputs/apk/debug/AIAvatar-v<version>-debug.apk

adb shell am start -n com.neethu.aiavatar_sdk/.SimpleDemoActivity
adb shell am start -n com.neethu.aiavatar_sdk/.multiavatar.MultiAvatarActivity
adb shell am start -n com.neethu.aiavatar_sdk/.debate.DebateActivity
adb shell am start -n com.neethu.aiavatar_sdk/.talkshow.TalkShowActivity
```

**Signing**: drop a `keystore.properties` at the repo root (four lines: `storeFile` / `storePassword` / `keyAlias` / `keyPassword`; both the file and the keystore are excluded by .gitignore), then `./gradlew :app:assembleRelease` produces a properly signed `app/build/outputs/apk/release/AIAvatar-v<version>-release.apk`; without that file it falls back to debug signing automatically, so a fresh clone just runs. Once you publish, guard the keystore forever — a signature change makes the update impossible to install over the existing app.

## Documentation

`docs/` holds the design notes and on-device acceptance records for every feature (in Chinese). Entry points related to this release:

| Topic | Documents |
|---|---|
| Inline-tag reliability | [inline-tag-reliability.md](docs/inline-tag-reliability.md) |
| Walking / collision / scene integration | [locomotion-feasibility.md](docs/locomotion-feasibility.md) · [collision-feasibility.md](docs/collision-feasibility.md) · [dream-bedroom-integration.md](docs/dream-bedroom-integration.md) |
| Props / accessories / VFX | [prop-system-feasibility.md](docs/prop-system-feasibility.md) · [accessory-feasibility.md](docs/accessory-feasibility.md) · [vfx-feasibility.md](docs/vfx-feasibility.md) |
| Multi-avatar / dance show / talk show / debate | [multi-avatar-feasibility.md](docs/multi-avatar-feasibility.md) · [multi-dance-feasibility.md](docs/multi-dance-feasibility.md) · [talkshow-feasibility.md](docs/talkshow-feasibility.md) · [debate-feasibility.md](docs/debate-feasibility.md) |
| SillyTavern assets / Companion / memory | [tavern-companion-feasibility.md](docs/tavern-companion-feasibility.md) · [memory-feasibility.md](docs/memory-feasibility.md) |
| PICO 4 XR | [xr-openxr-feasibility.md](docs/xr-openxr-feasibility.md) · [xr-app-feature-port-plan.md](docs/xr-app-feature-port-plan.md) |
| Gamepad / agent | [gamepad-control-feasibility.md](docs/gamepad-control-feasibility.md) · [agent-feasibility.md](docs/agent-feasibility.md) |
| Getting started | [project-guide.md](docs/project-guide.md) · [dev-onboarding.md](docs/dev-onboarding.md) |

The rest are maintainer documents such as architecture handoffs and debug protocols.

## Reference Projects & Acknowledgements

This project's implementation benefits greatly from the following open-source projects and asset sources:

**Rendering & model formats**

- [Filament](https://github.com/google/filament) (Google) — PBR rendering engine, the rendering foundation of `:corelib`
- [three-vrm](https://github.com/pixiv/three-vrm) (pixiv) — reference implementation for VRM runtime semantics (expression weights, hips dragging, gaze, and other behaviors aligned with it); the MToon toon shader is aligned against its renders as the baseline
- [VRM](https://vrm.dev/) (VRM Consortium) — the open 3D avatar model format and VRMA animation spec
- [OpenXR](https://www.khronos.org/openxr/) (Khronos Group) — the open XR standard and its official loader, the runtime foundation of `:avatar-xr`

**Orchestration & "lifelike" algorithms**

- [AIRI](https://github.com/moeru-ai/airi) (moeru-ai) — reference implementation for conversation orchestration and micro-motion algorithms: streaming sentence splitting, vowel-based lip sync, eye saccades, and system-prompt assembly were ported constant-by-constant, and the lip-sync calibration profiles are reused directly

**AI services & protocols**

- [edge-tts](https://github.com/rany2/edge-tts) — open-source implementation of the free Edge-TTS speech synthesis protocol; the source we aligned the `Sec-MS-GEC` auth algorithm with
- [SillyTavern](https://github.com/SillyTavern/SillyTavern) — definition of the character card (Tavern Card) format; the built-in presets include the official 5 cards ([SillyTavern-Content](https://github.com/SillyTavern/SillyTavern-Content))

**On-device perception**

- [MediaPipe](https://developers.google.com/mediapipe) (Google) — hand / face / pose Landmarkers; the perception foundation for Rock-Paper-Scissors judging, Look Over Here, and motion mimicry

**Motion & prop assets**

- [Mixamo](https://www.mixamo.com/) (Adobe) — source of the original motions for the built-in VRMA animation library (FBX → VRMA conversion)
- [Kenney](https://kenney.nl/) — CC0 furniture from the Furniture Kit is used for some of the built-in props (the rest are procedurally generated and released as CC0 as well)

Plus the open-source infrastructure of Kotlin Coroutines / Jetpack Compose / OkHttp / Room — our thanks to all of them.

## License

[Apache License 2.0](LICENSE)
