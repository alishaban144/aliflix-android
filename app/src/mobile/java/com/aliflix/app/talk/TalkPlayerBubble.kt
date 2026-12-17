package com.aliflix.app.talk

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.BackHandler
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.aliflix.app.ui.theme.AliflixAccentSecondary
import kotlin.math.roundToInt

@Composable internal fun TalkPlayerBubble(session: TalkVoiceSession, onStart: () -> Unit, onClose: () -> Unit, orbTransition: Modifier = Modifier,
    tracker: com.aliflix.app.ui.discover.DiscoverTouchTracker = remember { com.aliflix.app.ui.discover.DiscoverTouchTracker() },
    videoBounds: Rect? = null, captionBounds: Rect? = null,
    opened: Boolean = true, settledClosed: Boolean = false, onDuplex: (() -> Unit)? = null, duplex: DuplexAudio? = null) {
    fun Modifier.measured(key: String): Modifier = if (!com.aliflix.app.BuildConfig.DEBUG) this else onGloballyPositioned {
        session.debugCardBounds[key] = it.findRootCoordinates().localBoundingBoxOf(it, clipBounds = false)
    }
    val liveState by rememberTalkPresentation(session)
    val state = duplex?.presentation(liveState) ?: liveState
    var controls by rememberSaveable { mutableStateOf(false) }
    val typing = state.textMode
    val connected = duplex?.ready ?: session.playerVoiceReady()
    val draft = rememberSaveable(state.conversationId, stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue()) }
    var dragX by rememberSaveable { mutableFloatStateOf(0f) }
    var dragY by rememberSaveable { mutableFloatStateOf(0f) }
    var panelHeight by remember { mutableIntStateOf(0) }
    var dragging by remember { mutableStateOf(false) }
    var dragVelocityX by remember { mutableFloatStateOf(0f) }
    var glideBank by remember { mutableFloatStateOf(0f) }
    val dragLookOffset = remember { mutableStateOf<Offset?>(null) }
    val density = LocalDensity.current
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val composerFocus = remember { FocusRequester() }
    val motion = !settledClosed && com.aliflix.app.ui.common.rememberMobileMotionEnabled() && com.aliflix.app.ui.common.rememberMobileResumed() &&
        android.animation.ValueAnimator.areAnimatorsEnabled()
    val capturing = !typing && state.microphoneReady && !state.muted
    val observedActivity = talkOrbActivity(state, typing && !state.sending)
    val activity = if (capturing && observedActivity == TalkOrbActivity.CONNECT) TalkOrbActivity.LISTEN else observedActivity
    val appearance = remember(activity) { talkOrbAppearance(activity) }
    val lastUserLine = remember(state.lines) { state.lines.lastOrNull { it.role == "user" }?.text.orEmpty() }
    val lastAssistantLine = remember(state.lines) { state.lines.lastOrNull { it.role == "assistant" }?.text.orEmpty() }
    val emotionState = remember(activity, state.userSpeaking, lastUserLine, lastAssistantLine, state.cards.visible.size) {
        TalkOrbEmotionAnalyzer.classify(
            activity = activity,
            userSpeaking = state.userSpeaking,
            userText = lastUserLine,
            assistantText = lastAssistantLine,
            cardCount = state.cards.visible.size,
            idleSeconds = 0f,
        )
    }
    var playerBeat by remember { mutableStateOf(TalkOrbBeat.NONE) }
    var playerBeatSeq by remember { mutableIntStateOf(0) }
    var prevPlayerActivity by remember { mutableStateOf(activity) }
    var prevPlayerBarge by remember { mutableIntStateOf(state.bargeCount) }
    LaunchedEffect(activity, state.bargeCount, emotionState.beat) {
        val next = when {
            state.bargeCount > prevPlayerBarge -> TalkOrbBeat.BARGE_IN
            prevPlayerActivity in setOf(TalkOrbActivity.THINK, TalkOrbActivity.RECALL, TalkOrbActivity.OBSERVE) &&
                activity == TalkOrbActivity.SPEAK -> TalkOrbBeat.AHA
            emotionState.beat != TalkOrbBeat.NONE -> emotionState.beat
            else -> null
        }
        prevPlayerActivity = activity
        prevPlayerBarge = state.bargeCount
        if (next != null) {
            playerBeat = next
            playerBeatSeq++
        }
    }
    LaunchedEffect(dragging, motion) {
        if (!dragging) {
            if (!motion) {
                dragVelocityX = 0f
                glideBank = 0f
                dragLookOffset.value = null
                return@LaunchedEffect
            }
            dragLookOffset.value = null
            while (kotlin.math.abs(dragVelocityX) > 0.25f) {
                kotlinx.coroutines.delay(16L)
                dragVelocityX *= 0.80f
            }
            dragVelocityX = 0f
        }
    }
    val openingLine = remember(state.conversationId, opened) { state.lines.size }
    val lastUser = state.lines.indexOfLast { it.role == "user" }
    val currentLines = state.lines.drop(maxOf(openingLine,lastUser))
    val historyScroll = rememberLazyListState()
    val textMeasurer = rememberTextMeasurer()
    LaunchedEffect(controls, lastUser) {
        if (controls) historyScroll.scrollToItem(maxOf(openingLine, lastUser).coerceAtMost(state.lines.size))
    }
    fun dismissComposer() { focus.clearFocus(); keyboard?.hide() }
    fun returnToVoice() {
        dismissComposer()
        if(state.textMode) { session.usePlayerVoice(); onStart() }
    }
    fun send() {
        val text = draft.value.text.trim()
        if (text.isNotEmpty()) {
            session.sendText(text); draft.value = TextFieldValue(); dismissComposer(); controls = true
        }
    }
    BackHandler(enabled = opened && (controls || typing)) { if (typing) returnToVoice() else controls = false }
    LaunchedEffect(opened) {
        if (!opened) {
            controls = false
            dragging = false
        }
    }
    LaunchedEffect(settledClosed) {
        if (settledClosed) {
            dragX = 0f
            dragY = 0f
            draft.value = TextFieldValue()
        }
    }
    LaunchedEffect(controls, typing) {
        listOf("player-microphone", "player-expand", "player-full-input", "player-full-close", "player-full-send").forEach(session.debugCardBounds::remove)
        if (!controls) listOf("player-palette", "player-type", "player-close", "player-send", "player-exchange").forEach(session.debugCardBounds::remove)
        if (!typing) session.debugCardBounds.remove("player-input")
    }
    val composer = remember(state.conversationId, draft) { movableContentOf<Modifier, Boolean> { modifier, compact ->
        LaunchedEffect(compact) { withFrameNanos {}; composerFocus.requestFocus(); keyboard?.show() }
        Row(modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp)).background(Color.Black.copy(alpha=.24f)).padding(start=14.dp,end=4.dp),verticalAlignment=Alignment.CenterVertically) {
            BasicTextField(draft.value,{if(it.text.length<=1600)draft.value=it},Modifier.weight(1f).heightIn(min=48.dp)
                .focusRequester(composerFocus).measured("player-input").testTag("talk-player-input").semantics { contentDescription="Message Aliflix" },
                textStyle=TextStyle(color=Color(0xFFF4F0FF),fontSize=15.sp,lineHeight=21.sp),cursorBrush=SolidColor(AliflixAccentSecondary),
                singleLine=compact,minLines=1,maxLines=if(compact)1 else 3,keyboardOptions=KeyboardOptions(imeAction=ImeAction.Send),keyboardActions=KeyboardActions(onSend={send()}),
                decorationBox={inner->Box(Modifier.fillMaxWidth().padding(vertical=12.dp)) { inner() }})
            IconButton(onClick=::send,enabled=draft.value.text.isNotBlank(),modifier=Modifier.size(48.dp).measured("player-send")) {
                Icon(Icons.AutoMirrored.Rounded.Send,"Send",tint=AliflixAccentSecondary,modifier=Modifier.size(21.dp))
            }
        }
    } }
    var overlayWindowOrigin by remember { mutableStateOf<Offset?>(null) }
    var overlayRootOrigin by remember { mutableStateOf(Offset.Zero) }
    BoxWithConstraints(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).imePadding().padding(12.dp)
        .onGloballyPositioned {
            overlayWindowOrigin = it.positionInWindow()
            overlayRootOrigin = it.localToRoot(Offset.Zero)
        }.then(if (opened) Modifier.testTag("talk-player-bubble")
            else Modifier.clearAndSetSemantics { hideFromAccessibility() })) {
        val orbSize = 76.dp
        val maxX = with(density) { (maxWidth - orbSize).toPx().coerceAtLeast(0f) }
        val maxY = with(density) { (maxHeight - orbSize).toPx().coerceAtLeast(0f) }
        val top = with(density) { (if (maxHeight > 320.dp) 96.dp else 0.dp).toPx() }.coerceAtMost(maxY)
        val orbX = (maxX + dragX).coerceIn(0f, maxX)
        val orbY = (top + dragY).coerceIn(0f, maxY)
        val paletteWidth = minOf(380.dp, maxWidth)
        val gap = with(density) { 8.dp.toPx() }
        val palettePixels = with(density) { paletteWidth.toPx() }
        val orbPixels = with(density) { orbSize.toPx() }
        val roomLeft = orbX >= palettePixels + gap
        val paletteX = if(roomLeft) orbX-palettePixels-gap else (orbX+orbPixels-palettePixels).coerceIn(0f,(maxX+orbPixels-palettePixels).coerceAtLeast(0f))
        val heightPixels = with(density) { maxHeight.toPx() }
        val radius = orbPixels / 2f
        val home = Offset(orbX + radius, orbY + radius)
        val viewport = Rect(radius, radius, maxX + radius, maxY + radius)
        val visibleFrame = overlayWindowOrigin?.let { origin -> videoBounds?.translate(-origin) }
        val thinking = !typing && connected && state.phase!="Speaking" &&
            (state.phase=="Thinking" || activity==TalkOrbActivity.OBSERVE || activity==TalkOrbActivity.RECALL)
        val target = if(!controls && !typing && !dragging && (state.phase=="Speaking" || thinking))
            visibleFrame?.let { frame ->
                state.frameTarget?.inVideo(frame)?.intersect(Rect(0f,0f,maxX+orbPixels,heightPixels))
                    ?.takeUnless { it.isEmpty }
            } else null
        val captions = overlayWindowOrigin?.let { origin -> captionBounds?.translate(-origin) }
        var orbCenter by remember { mutableStateOf(home) }
        var hasSceneTravel by remember { mutableStateOf(false) }
        val glide = remember { Animatable(0f) }
        val speaking = state.phase == "Speaking"
        val floatClock = com.aliflix.app.ui.common.rememberMobileAnimationClock(motion)
        val floatDistance = with(density) { .55.dp.toPx() }
        LaunchedEffect(target,home,viewport,captions,motion,dragging,speaking,controls,typing) {
            if(!motion || dragging || controls || typing || target==null && !speaking && !hasSceneTravel) {
                orbCenter = home
                hasSceneTravel = false
                return@LaunchedEffect
            }
            val from = Offset(orbCenter.x.coerceIn(viewport.left,viewport.right),
                orbCenter.y.coerceIn(viewport.top,viewport.bottom))
            if(target==null && speaking) return@LaunchedEffect
            val destination = target?.let { talkOrbBesideTarget(it,from,viewport,radius,captions) } ?: home
            val distance = (destination-from).getDistance()
            if(distance<1f) {
                if(target==null)hasSceneTravel=false
                return@LaunchedEffect
            }
            val control = talkOrbGlideControl(from,destination,viewport,radius,target,captions)
            val duration = (330 + 115 * distance / (2 * radius)).roundToInt().coerceIn(420,990)
            hasSceneTravel = true
            glide.snapTo(0f)
            var prevPoint = from
            glide.animateTo(1f,keyframes {
                durationMillis = duration
                0f at 0 using LinearOutSlowInEasing
                .14f at (duration * .24f).roundToInt() using FastOutSlowInEasing
                .82f at (duration * .70f).roundToInt() using LinearOutSlowInEasing
                1f at duration
            }) {
                val pt = talkOrbGlidePoint(from,control,destination,value)
                val stepDx = pt.x - prevPoint.x
                prevPoint = pt
                glideBank = (stepDx * 0.45f).coerceIn(-7f, 7f)
                orbCenter = pt
            }
            glideBank = 0f
            if(target==null)hasSceneTravel=false
        }
        val downStart=if(roomLeft)orbY else orbY+orbPixels+gap
        val upEnd=if(roomLeft)orbY+orbPixels else orbY-gap
        val growDown=heightPixels-downStart>=upEnd
        val panelLimit=with(density) { (if(growDown)heightPixels-downStart else upEnd).coerceAtLeast(100.dp.toPx()).toDp() }
        val estimatedHeight = (panelHeight.takeIf { it > 0 } ?: with(density) { 180.dp.roundToPx() }).coerceAtMost(with(density){panelLimit.roundToPx()})
        val paletteY = (if(growDown)downStart else upEnd-estimatedHeight)
            .coerceIn(0f,(heightPixels-estimatedHeight).coerceAtLeast(0f))
        Box(Modifier.absoluteOffset { IntOffset(paletteX.roundToInt(), paletteY.roundToInt()) }) {
            AnimatedVisibility(opened && controls,
                enter = if(motion) fadeIn(tween(180))+scaleIn(initialScale=.97f) else EnterTransition.None,
                exit = ExitTransition.None) {
                Surface(Modifier.width(paletteWidth).heightIn(max=panelLimit).animateContentSize(androidx.compose.animation.core.tween(if(motion)260 else 0)).onSizeChanged { panelHeight=it.height }.measured("player-palette").testTag("talk-inline-conversation"),
                    shape=RoundedCornerShape(28.dp),color=Color(0xFF151422),shadowElevation=14.dp) {
                    Column(Modifier.padding(12.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                        // In a landscape IME viewport, share the controls/composer row so history retains a touchable reading area.
                        val compactComposer=typing&&LocalConfiguration.current.orientation==android.content.res.Configuration.ORIENTATION_LANDSCAPE
                        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.End) {
                            if(compactComposer)composer(Modifier.weight(1f),true)
                            if (activity == TalkOrbActivity.UNAVAILABLE)
                                ScenePaletteButton(Icons.Rounded.Refresh, "Reconnect", onClick=duplex?.retry ?: onStart)
                            else if (!typing)
                                ScenePaletteButton(if (state.muted) Icons.Rounded.MicOff else Icons.Rounded.Mic,
                                    if (state.muted) "Unmute microphone" else "Mute microphone", active=state.muted,
                                    onClick=duplex?.toggleMute ?: session::toggleMute)
                            if (duplex != null) {
                                ScenePaletteButton(Icons.Rounded.GraphicEq, "Live 1 & tools", Modifier.semantics { stateDescription=appearance.label }) {
                                    controls = false
                                    duplex.switchToLive()
                                }
                            } else {
                                if (!typing && onDuplex != null) {
                                    ScenePaletteButton(Icons.Rounded.RecordVoiceOver, "Duplex voice", Modifier.testTag("talk-player-duplex")) {
                                        controls = false
                                        onDuplex()
                                    }
                                }
                                ScenePaletteButton(if(typing)Icons.Rounded.GraphicEq else Icons.Rounded.Keyboard,
                                    if(typing)"Voice conversation" else "Type",Modifier.measured("player-type").semantics { selected=typing },active=typing) {
                                    if(typing) returnToVoice() else { session.setTextMode(true); onStart() }
                                }
                            }
                            ScenePaletteButton(Icons.Rounded.Close,"Close Talk",Modifier.measured("player-close")) { dismissComposer();onClose() }
                        }
                        val bodyStyle=MaterialTheme.typography.bodyLarge.copy(fontSize=16.sp,lineHeight=25.sp)
                        val textWidth=with(density){(paletteWidth-64.dp).roundToPx().coerceAtLeast(1)}
                        val currentHeight=currentLines.filter { it.text.isNotBlank() }.sumOf { line ->
                            textMeasurer.measure(line.text,bodyStyle,constraints=Constraints(maxWidth=textWidth)).size.height + with(density){20.dp.roundToPx()}
                        }
                        val readingHeight=with(density){currentHeight.toDp()}.coerceAtLeast(96.dp)
                            .coerceAtMost((panelLimit-if(typing&&!compactComposer)132.dp else 80.dp).coerceAtLeast(64.dp))
                        if(typing||state.lines.isNotEmpty())LazyColumn(Modifier.fillMaxWidth().height(readingHeight).weight(1f,fill=false)
                            .measured("player-exchange").testTag("talk-inline-exchange"),state=historyScroll) {
                            itemsIndexed(state.lines,key={index,_->"line-$index"}) { _,line ->
                                if(line.text.isNotBlank())androidx.compose.foundation.text.selection.SelectionContainer {
                                    Text(line.text,Modifier.fillMaxWidth().padding(horizontal=10.dp,vertical=10.dp),
                                        color=if(line.role=="user")Color(0xFFBCB2D6) else Color(0xFFF4F0FF),style=bodyStyle)
                                }
                            }
                            item(key="live-edge") { Spacer(Modifier.height(if(currentLines.isEmpty())readingHeight else
                                (96.dp-with(density){currentHeight.toDp()}).coerceAtLeast(0.dp))) }
                        }
                        if(typing&&talkShowsResponseProgress(state.sending,state.answerComplete))TalkThinking(motion,Modifier.padding(horizontal=10.dp))
                        if(typing&&!compactComposer)composer(Modifier,false)
                    }
                }
            }
        }
        // Clip the interaction layer too: clipping only the halo Canvas leaves
        // Compose's bounded pressed indication as a visible rectangular square.
        val animatedDragBank by animateFloatAsState(
            targetValue = if (motion) (dragVelocityX * 0.35f).coerceIn(-10f, 10f) + glideBank else 0f,
            animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
            label = "player-orb-bank",
        )
        Box(Modifier.absoluteOffset {
            val center=if(dragging || !hasSceneTravel)home else orbCenter
            val drift=if(motion && connected && !controls && !typing && !dragging && !speaking && !hasSceneTravel)
                kotlin.math.sin(floatClock.value * .94f) * floatDistance else 0f
            IntOffset((center.x.coerceIn(viewport.left,viewport.right)-radius).roundToInt(),
                ((center.y+drift).coerceIn(viewport.top,viewport.bottom)-radius).roundToInt())
        }.graphicsLayer {
            rotationZ = animatedDragBank
        }.then(orbTransition).size(orbSize).clip(CircleShape).testTag("talk-player-orb-container").measured("player-orb").then(
            if (!opened) Modifier else Modifier.semantics {
            contentDescription="Talk controls";stateDescription=appearance.label
            customActions=listOf(CustomAccessibilityAction("Move to other side") { dragX=if(orbX>maxX/2)-maxX else 0f;true })
        }.clickable(role=Role.Button,onClickLabel=if(controls)"Collapse conversation" else "Expand conversation") {
            controls=!controls
            if(!controls)returnToVoice()
            playerBeat = TalkOrbBeat.PLAYFUL_WINK
            playerBeatSeq++
        }
            .pointerInput(maxX,maxY,top) {
                detectDragGestures(
                    onDragStart={controls=false;dragging=true;dragVelocityX=0f},
                    onDragEnd={dragging=false;dragLookOffset.value=null},
                    onDragCancel={dragging=false;dragLookOffset.value=null},
                ) { change,delta ->
                    change.consume()
                    dragX=(dragX+delta.x).coerceIn(-maxX,0f)
                    dragY=(dragY+delta.y).coerceIn(-top,maxY-top)
                    dragVelocityX = (dragVelocityX * 0.65f + delta.x * 0.55f).coerceIn(-35f, 35f)
                    dragLookOffset.value = Offset(
                        (orbX + radius + delta.x * 18f) + overlayRootOrigin.x,
                        (orbY + radius + delta.y * 18f) + overlayRootOrigin.y,
                    )
                }
            })) {
            TalkLiveOrb(state.phase,duplex?.level ?: { session.state.value.level },motion,Modifier.fillMaxSize().testTag("talk-player-orb"),activity=activity,tracker=tracker,
                attention=dragLookOffset.value ?: target?.center?.plus(overlayRootOrigin),
                sceneFocus=target!=null,faceFloat=false,
                compactHalo=true, haloReady=!typing && (connected && talkVoiceHaloReady(state) || capturing),
                eyesClosed=!opened,blinkOnConnect=capturing,
                playerThinking=thinking,
                emotionState=emotionState,
                userSpeaking=state.userSpeaking,
                prosody=duplex?.prosody ?: session::currentOutputProsody,
                activeBeat=playerBeat,
                beatSeq=playerBeatSeq)
        }
    }
}

@Composable private fun ScenePaletteButton(icon:ImageVector,label:String,modifier:Modifier=Modifier,active:Boolean=false,onClick:()->Unit) {
    IconButton(onClick=onClick,modifier=modifier.size(48.dp).clip(CircleShape).background(if(active)AliflixAccentSecondary.copy(alpha=.19f)else Color.Transparent)) {
        Icon(icon,label,Modifier.size(21.dp),tint=if(active)AliflixAccentSecondary else Color(0xFFD5D0E3))
    }
}
