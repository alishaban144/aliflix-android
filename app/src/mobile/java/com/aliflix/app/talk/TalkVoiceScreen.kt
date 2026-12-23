package com.aliflix.app.talk

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.Typeface
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.ClipEntry
import kotlinx.coroutines.launch
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import com.aliflix.app.ui.discover.DiscoverLiveOrb
import com.aliflix.app.ui.discover.DiscoverTouchTracker
import com.aliflix.app.ui.discover.observeDiscoverTouches
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidPath
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aliflix.app.ui.common.*
import com.aliflix.app.ui.theme.*
import kotlin.math.*
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TalkVoiceScreen(session: TalkVoiceSession, onStart: () -> Unit, onClose: () -> Unit, touchTracker:DiscoverTouchTracker?=null,
    playerOverlay:Boolean=false,composerDraft:MutableState<TextFieldValue>?=null,showComposer:Boolean=false,showTranscript:Boolean=false,initialOrbPose:TalkOrbPose?=null,
    onDuplex: (() -> Unit)? = null, duplex: DuplexAudio? = null) {
    val liveState by rememberTalkPresentation(session)
    val state = duplex?.presentation(liveState) ?: liveState
    val titleContext=LocalContext.current
    fun openTitle(title:TalkTitleCard){titleContext.startActivity(Intent(titleContext,TalkTitleActivity::class.java).putExtra("title",title.media().toJson().toString()))}
    val chats by session.history.chats.collectAsState()
    val syncStatus by session.history.status.collectAsState()
    val missions by session.agent.missions.collectAsState()
    val downloads by session.downloadWork.jobs.collectAsState()
    var recent by remember { mutableStateOf(false) }
    var privacy by remember { mutableStateOf(false) }
    var voices by remember { mutableStateOf(false) }
    var settings by remember { mutableStateOf(false) }
    var agentTasks by remember { mutableStateOf((titleContext as? android.app.Activity)?.intent?.getBooleanExtra("agentTasks",false)==true) }
    val localDraft=rememberSaveable(state.conversationId,stateSaver=TextFieldValue.Saver) { mutableStateOf(TextFieldValue()) }
    var draft by (composerDraft ?: localDraft)
    val chatLayout=duplex==null&&(state.textMode||showComposer||showTranscript)
    val composerFocus=remember{FocusRequester()}
    val keyboard=LocalSoftwareKeyboardController.current
    fun Modifier.playerMeasured(key:String)=if(!com.aliflix.app.BuildConfig.DEBUG||!playerOverlay)this else onGloballyPositioned{session.debugCardBounds[key]=it.findRootCoordinates().localBoundingBoxOf(it,clipBounds=false)}
    LaunchedEffect(showComposer,state.conversationId) {
        if(showComposer){withFrameNanos{};composerFocus.requestFocus();keyboard?.show()}
    }
    var deleteHistory by remember { mutableStateOf(false) }
    LaunchedEffect(state.panelRequest){
        when(state.panelRequest){"agent_tasks"->agentTasks=true;"talk_voices"->voices=true;"talk_privacy"->privacy=true;"recent_chats"->{recent=true;session.history.refresh()}}
        if(state.panelRequest.isNotEmpty())session.consumePanelRequest()
    }
    val localTracker=remember { DiscoverTouchTracker() }
    val tracker=touchTracker ?: localTracker
    val resumed=rememberMobileResumed()
    val motion=rememberMobileMotionEnabled() && resumed
    val orbActivity=talkOrbActivity(state)
    val orbAppearance=remember(orbActivity) { talkOrbAppearance(orbActivity) }
    val lastUserLine = remember(state.lines) { state.lines.lastOrNull { it.role == "user" }?.text.orEmpty() }
    val lastAssistantLine = remember(state.lines) { state.lines.lastOrNull { it.role == "assistant" }?.text.orEmpty() }
    var idleListeningSeconds by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(state.phase, state.userSpeaking, state.sending, state.cards.visible.size) {
        idleListeningSeconds = 0f
        if (state.phase == "Listening" && !state.userSpeaking && !state.sending) {
            while (true) {
                kotlinx.coroutines.delay(1_000L)
                idleListeningSeconds += 1f
            }
        }
    }
    val emotionState = remember(
        orbActivity, state.userSpeaking, lastUserLine, lastAssistantLine, state.cards.visible.size, (idleListeningSeconds / 2f).toInt(),
    ) {
        TalkOrbEmotionAnalyzer.classify(
            activity = orbActivity,
            userSpeaking = state.userSpeaking,
            userText = lastUserLine,
            assistantText = lastAssistantLine,
            cardCount = state.cards.visible.size,
            idleSeconds = idleListeningSeconds,
        )
    }
    var activeBeat by remember { mutableStateOf(TalkOrbBeat.NONE) }
    var beatSeq by remember { mutableIntStateOf(0) }
    var prevActivity by remember { mutableStateOf(orbActivity) }
    var prevCards by remember { mutableIntStateOf(state.cards.visible.size) }
    var prevBarge by remember { mutableIntStateOf(state.bargeCount) }
    LaunchedEffect(orbActivity, state.cards.visible.size, state.bargeCount, emotionState.beat) {
        val nextBeat = when {
            state.bargeCount > prevBarge -> TalkOrbBeat.BARGE_IN
            prevActivity in setOf(TalkOrbActivity.THINK, TalkOrbActivity.RECALL, TalkOrbActivity.OBSERVE) &&
                orbActivity == TalkOrbActivity.SPEAK -> TalkOrbBeat.AHA
            state.cards.visible.size > prevCards && state.cards.visible.isNotEmpty() -> TalkOrbBeat.CARD_REVEAL
            emotionState.beat != TalkOrbBeat.NONE -> emotionState.beat
            else -> null
        }
        prevActivity = orbActivity
        prevCards = state.cards.visible.size
        prevBarge = state.bargeCount
        if (nextBeat != null) {
            activeBeat = nextBeat
            beatSeq++
        }
    }
    val playerMoment=remember(playerOverlay,state.phase,state.conversationId) {
        if(playerOverlay)TalkPlayerConnection.current()?.talkSnapshot()?.let { player ->
            val seconds=player.optDouble("positionSeconds",0.0).toInt().coerceAtLeast(0)
            player.optString("title").takeIf { it.isNotBlank() }?.let { "$it · ${seconds/60}:${(seconds%60).toString().padStart(2,'0')}" }
        } else null
    }
    LaunchedEffect(resumed,agentTasks){
        if(resumed&&!agentTasks)while(true){
            runCatching{session.agent.refresh()}
            kotlinx.coroutines.delay(if(missions.any{it.optString("status") in setOf("queued","running")})6000 else 30000)
        }
    }
    val keyboardOpen=WindowInsets.ime.getBottom(LocalDensity.current)>0
    val density=LocalDensity.current
    var orbAnchor by remember{mutableStateOf(Rect.Zero)}
    var chatCorner by remember { mutableStateOf(Rect.Zero) }
    LaunchedEffect(chatLayout) { orbAnchor = Rect.Zero; chatCorner = Rect.Zero }
    var screenOrigin by remember{mutableStateOf(Offset.Zero)}
    var screenSize by remember{mutableStateOf(IntSize.Zero)}
    val cardBounds=remember{mutableStateMapOf<String,Rect>()}
    fun anchor(modifier:Modifier)=modifier.onGloballyPositioned{orbAnchor=it.boundsInRoot()}

    if(agentTasks)TalkAgentSheet(session,{agentTasks=false},::openTitle)
    BackHandler { if(agentTasks)agentTasks=false else if(recent)recent=false else if(voices)voices=false else if(privacy)privacy=false else onClose() }
    LaunchedEffect(duplex == null) { if (duplex == null) onStart() }
    val idle=state.phase in listOf("Ready","Resume","Reconnect","Microphone permission","Audio unavailable","Try again later","Opened elsewhere")
    val haptics=LocalHapticFeedback.current
    fun send(){if(draft.text.isNotBlank()){haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove);session.sendText(draft.text);draft=TextFieldValue()}}
    BoxWithConstraints(Modifier.fillMaxSize().background(AliflixBackgroundBase).imePadding().observeDiscoverTouches(tracker).onGloballyPositioned{screenOrigin=it.boundsInRoot().topLeft;screenSize=it.size}.testTag("talk-screen")) {
        val compactComposer=chatLayout&&maxHeight<320.dp
        Box(Modifier.fillMaxSize().background(Brush.radialGradient(
            listOf(AliflixAccentSecondary.copy(alpha=if(chatLayout).035f else .085f),Color.Transparent),
            center=Offset(screenSize.width*.5f,screenSize.height*.36f),radius=(screenSize.height*.66f).coerceAtLeast(1f))))
        Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.systemBars.union(WindowInsets.displayCutout)).padding(horizontal=20.dp)) {
            Row(Modifier.fillMaxWidth().padding(vertical=if(compactComposer)0.dp else 8.dp),verticalAlignment=Alignment.CenterVertically) {
                if (!chatLayout) {
                    if (duplex != null || onDuplex != null) {
                        Row(
                            Modifier
                                .clip(RoundedCornerShape(18.dp))
                                .background(AliflixSurfaceDefaults.color(AliflixSurfaceLevel.Elevated))
                                .padding(3.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            val liveSelected = duplex == null
                            Text(
                                "Live",
                                color = if (liveSelected) AliflixBackgroundBase else AliflixContentSecondary,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(15.dp))
                                    .background(if (liveSelected) AliflixAccentSecondary else Color.Transparent)
                                    .clickable(enabled = !liveSelected) { duplex?.switchToLive() }
                                    .padding(horizontal = 12.dp, vertical = 6.dp)
                                    .testTag("talk-mode-live"),
                            )
                            Text(
                                "Duplex",
                                color = if (!liveSelected) AliflixBackgroundBase else AliflixContentSecondary,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(15.dp))
                                    .background(if (!liveSelected) AliflixAccentSecondary else Color.Transparent)
                                    .clickable(enabled = liveSelected) { onDuplex?.invoke() }
                                    .padding(horizontal = 12.dp, vertical = 6.dp)
                                    .testTag("talk-mode-duplex"),
                            )
                        }
                    }
                    Spacer(Modifier.weight(1f))
                } else Column(Modifier.weight(1f)) {
                    Text("Talk",color=AliflixContentPrimary,fontSize=if(compactComposer)20.sp else 25.sp,fontWeight=FontWeight.SemiBold,maxLines=1,overflow=TextOverflow.Ellipsis)
                    if(!compactComposer&&playerMoment!=null)Text(playerMoment,color=AliflixContentSecondary,fontSize=12.sp,maxLines=1,overflow=TextOverflow.Ellipsis,modifier=Modifier.padding(top=4.dp))
                }
                if (duplex != null) {
                    AliflixIconButton(onClick=duplex.switchToLive, modifier=Modifier.semantics { stateDescription=orbAppearance.label }) {
                        Icon(Icons.Rounded.GraphicEq, "Live 1 & tools", tint=AliflixAccentSecondary)
                    }
                    Box {
                        AliflixIconButton(onClick={settings=true}) { Icon(Icons.Rounded.MoreHoriz,"Conversation settings",tint=AliflixContentSecondary) }
                        DropdownMenu(expanded=settings,onDismissRequest={settings=false}) {
                            DropdownMenuItem(text={Text("Recent chats")},onClick={recent=true;session.history.refresh();settings=false},leadingIcon={Icon(Icons.Rounded.History,null)},modifier=Modifier.testTag("talk-recent-chats"))
                            DropdownMenuItem(text={Text("New chat")},onClick={duplex.newChat();draft=TextFieldValue();settings=false},leadingIcon={Icon(Icons.Rounded.AddComment,null)})
                            DropdownMenuItem(text={Text("Choose voice")},onClick={voices=true;settings=false},leadingIcon={Icon(Icons.Rounded.GraphicEq,null)},modifier=Modifier.testTag("talk-voice-picker"))
                            DropdownMenuItem(text={Text("Live 1")},onClick={settings=false;duplex.switchToLive()},leadingIcon={Icon(Icons.Rounded.RecordVoiceOver,null)},modifier=Modifier.testTag("talk-switch-live"))
                            DropdownMenuItem(text={Text("Background work")},onClick={agentTasks=true;settings=false},leadingIcon={Icon(Icons.Rounded.Workspaces,null)})
                            DropdownMenuItem(text={Text("Privacy")},onClick={privacy=true;settings=false},leadingIcon={Icon(Icons.Rounded.PrivacyTip,null)})
                        }
                    }
                } else {
                    AliflixIconButton(onClick={session.setTextMode(!state.textMode);onStart()},modifier=Modifier.testTag("talk-chat-mode").semantics { stateDescription=if(state.textMode)"Text chat selected" else "Voice selected" }) {
                        Icon(if(state.textMode)Icons.Rounded.GraphicEq else Icons.Rounded.EditNote,if(state.textMode)"Voice conversation" else "Chat",tint=AliflixAccentSecondary)
                    }
                    Box {
                        AliflixIconButton(onClick={settings=true}) { Icon(Icons.Rounded.MoreHoriz,"Conversation settings",tint=AliflixContentSecondary) }
                        DropdownMenu(expanded=settings,onDismissRequest={settings=false}) {
                            DropdownMenuItem(text={Text("Recent chats")},onClick={recent=true;session.history.refresh();settings=false},leadingIcon={Icon(Icons.Rounded.History,null)},modifier=Modifier.testTag("talk-recent-chats"))
                            DropdownMenuItem(text={Text("New chat")},onClick={session.newChat();draft=TextFieldValue();settings=false;onStart()},leadingIcon={Icon(Icons.Rounded.AddComment,null)})
                            DropdownMenuItem(text={Text("Choose voice")},onClick={voices=true;settings=false},leadingIcon={Icon(Icons.Rounded.GraphicEq,null)},modifier=Modifier.testTag("talk-voice-picker"))
                            if (!chatLayout) onDuplex?.let { open ->
                                DropdownMenuItem(text={ Text("Duplex voice") },onClick={ settings=false; open() },
                                    leadingIcon={ Icon(Icons.Rounded.RecordVoiceOver,null) },modifier=Modifier.testTag("talk-open-duplex"))
                            }
                            DropdownMenuItem(text={Text("Background work")},onClick={agentTasks=true;settings=false},leadingIcon={Icon(Icons.Rounded.Workspaces,null)})
                            DropdownMenuItem(text={Text("Privacy")},onClick={privacy=true;settings=false},leadingIcon={Icon(Icons.Rounded.PrivacyTip,null)})
                        }
                    }
                }
                AliflixIconButton(onClick=onClose,modifier=Modifier.testTag("talk-conversation-close").playerMeasured("player-full-close")) { Icon(if(playerOverlay)Icons.Rounded.CloseFullscreen else Icons.Rounded.Close,if(playerOverlay)"Return to player" else "Close conversation",tint=AliflixContentPrimary) }
            }
            val activeWork=missions.count{it.optString("status") in setOf("queued","running","waiting","needs_input","paused")}+downloads.count{it.stage !in setOf("Cancelled","Completed")}
            if(chatLayout && activeWork>0)TextButton(onClick={agentTasks=true},modifier=Modifier.align(Alignment.End).testTag("talk-active-work")){
                Icon(Icons.Rounded.Workspaces,null,Modifier.size(16.dp));Spacer(Modifier.width(8.dp));Text("$activeWork active",fontSize=12.sp)
            }
            if(chatLayout) {
                val docked = state.lines.isNotEmpty() || keyboardOpen || compactComposer
                Row(Modifier.fillMaxWidth().padding(bottom=if(compactComposer) 0.dp else 8.dp),verticalAlignment=Alignment.CenterVertically) {
                    if(docked) Spacer(Modifier.size(if(compactComposer) 40.dp else 56.dp)
                        .onGloballyPositioned { chatCorner=it.boundsInRoot() })
                    Spacer(Modifier.weight(1f))
                    AliflixIconButton(onClick={session.newChat();draft=TextFieldValue();onStart()}) { Icon(Icons.Rounded.AddComment,"New chat",tint=AliflixAccentSecondary) }
                }
                val list=rememberLazyListState()
                val questionIndex=state.lines.indexOfLast { it.role=="user" }
                val currentQuestionIndex by rememberUpdatedState(questionIndex)
                var manualScrollQuestion by remember(state.conversationId) { mutableIntStateOf(-1) }
                LaunchedEffect(list.interactionSource) {
                    list.interactionSource.interactions.collect { interaction ->
                        if(interaction is DragInteraction.Start)manualScrollQuestion=currentQuestionIndex
                    }
                }
                val followLatestTurn=questionIndex>=0&&manualScrollQuestion!=questionIndex
                val lastLine=state.lines.lastOrNull()
                val activeTurnScrollKey=if(questionIndex>=0) {
                    "${state.lines.size}:${lastLine?.role}:${lastLine?.text?.length?:0}:${lastLine?.titles?.size?:0}:${state.sending}:${state.answerComplete}"
                }else ""
                LaunchedEffect(state.conversationId,questionIndex,followLatestTurn,activeTurnScrollKey) {
                    if(!followLatestTurn)return@LaunchedEffect
                    var attempts=0
                    while(followLatestTurn&&list.layoutInfo.totalItemsCount<=questionIndex&&attempts++<4) {
                        withFrameNanos {}
                    }
                    if(!followLatestTurn||questionIndex>=list.layoutInfo.totalItemsCount)return@LaunchedEffect
                    withFrameNanos {}
                    if(followLatestTurn&&questionIndex<list.layoutInfo.totalItemsCount) {
                        list.scrollToItem(questionIndex)
                    }
                }
                if(state.lines.isEmpty()) Box(Modifier.weight(1f).fillMaxWidth(),contentAlignment=Alignment.Center) {
                    if(!docked)Box(anchor(Modifier.size(116.dp)))
                } else Box(Modifier.weight(1f).fillMaxWidth()) {
                  LazyColumn(Modifier.fillMaxSize().testTag("talk-messages"),state=list,verticalArrangement=Arrangement.spacedBy(18.dp),contentPadding=PaddingValues(top=16.dp,bottom=24.dp)) {
                    items(state.lines.size,key={it}) { index ->
                        val line=state.lines[index]
                        Column(Modifier.fillMaxWidth(),horizontalAlignment=if(line.role=="user")Alignment.End else Alignment.Start) {
                            if(line.text.isNotBlank())Surface(color=if(line.role=="user")AliflixAccentSecondary.copy(alpha=.14f) else Color.Transparent,
                                shape=RoundedCornerShape(22.dp,22.dp,if(line.role=="user")6.dp else 22.dp,if(line.role=="user")22.dp else 6.dp),
                                border=null,
                                modifier=Modifier.widthIn(max=520.dp)) {
                                SelectionContainer { Text(remember(line.text,line.role){if(line.role=="assistant")talkFormattedAnswer(line.text)else androidx.compose.ui.text.AnnotatedString(line.text)},Modifier.padding(horizontal=if(line.role=="user")16.dp else 2.dp,vertical=12.dp),color=AliflixContentPrimary,fontSize=16.sp,lineHeight=25.sp) }
                            }
                            if(line.titles.isNotEmpty())TalkTitleCards(line.titles,::openTitle,Modifier.padding(top=if(line.text.isNotBlank())8.dp else 2.dp),motion=motion,collection=true,
                                onBounds={key,bounds->if(com.aliflix.app.BuildConfig.DEBUG)session.debugCardBounds[key]=bounds})
                            TalkSources(line.sources)
                            if(index==state.lines.lastIndex&&line.role=="assistant"&&line.titles.isNotEmpty()&&!state.sending) {
                                LazyRow(horizontalArrangement=Arrangement.spacedBy(8.dp),modifier=Modifier.padding(top=6.dp)) {
                                    if(line.titles.any{it.type==com.aliflix.app.model.MediaType.TV}) {
                                        item { SuggestionChip(onClick={session.sendText("Only ended series. Keep the other constraints from this search.")},label={Text("Ended")},border=null,colors=AliflixSurfaceDefaults.suggestionChipColors()) }
                                        item { SuggestionChip(onClick={session.sendText("Only running series. Keep the other constraints from this search.")},label={Text("Running")},border=null,colors=AliflixSurfaceDefaults.suggestionChipColors()) }
                                    }
                                    item { SuggestionChip(onClick={session.sendText("More different titles with the same constraints. Exclude the ones already shown.")},label={Text("More")},border=null,colors=AliflixSurfaceDefaults.suggestionChipColors()) }
                                    item {
                                        val currentYear = remember { java.time.LocalDate.now().year }
                                        val kind = if (line.titles.isNotEmpty() && line.titles.all { it.type == com.aliflix.app.model.MediaType.TV }) "series" else "movies"
                                        SuggestionChip(onClick={session.sendText("Only $kind from $currentYear. Keep the other constraints.")},label={Text("$currentYear")},border=null,colors=AliflixSurfaceDefaults.suggestionChipColors())
                                    }
                                    item { SuggestionChip(onClick={session.sendText("Only recent titles from the last 3 years. Keep the other constraints.")},label={Text("Recent")},border=null,colors=AliflixSurfaceDefaults.suggestionChipColors()) }
                                    item { SuggestionChip(onClick={session.sendText("Pick the best one from these options.")},label={Text("Pick one")},border=null,colors=AliflixSurfaceDefaults.suggestionChipColors()) }
                                }
                            }

                            if(line.role=="assistant"&&line.text.isNotBlank()&&(!state.sending||state.answerComplete||index<state.lines.lastIndex)) {
                                val clipboard=LocalClipboard.current
                                val actionScope=rememberCoroutineScope()
                                Row(verticalAlignment=Alignment.CenterVertically) {
                                    IconButton(onClick={actionScope.launch { clipboard.setClipEntry(ClipEntry(android.content.ClipData.newPlainText("Aliflix reply",line.text))) }}) { Icon(Icons.Rounded.ContentCopy,"Copy reply",tint=AliflixContentTertiary,modifier=Modifier.size(16.dp)) }

                                }
                            }
                        }
                    }
                    if(talkShowsResponseProgress(state.sending,state.answerComplete))item(key="response-status") { Row(verticalAlignment=Alignment.CenterVertically,modifier=Modifier.semantics { liveRegion=LiveRegionMode.Polite; contentDescription="Loading response" }.testTag("talk-response-status")) {
                        TalkThinking(motion)
                    } }
                  }

                }
                val chatError=state.phase in listOf("Reconnect","Try again later","Audio unavailable","Reply unavailable")
                if(chatError&&!state.sending) {
                    Surface(
                        color=AliflixSurfaceDefaults.color(AliflixSurfaceLevel.Elevated),
                        shape=RoundedCornerShape(16.dp),
                        border=null,
                        modifier=Modifier.fillMaxWidth().padding(bottom=6.dp).testTag("talk-chat-recovery"),
                    ) {
                        Row(Modifier.fillMaxWidth().padding(horizontal=14.dp,vertical=10.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                            Icon(Icons.Rounded.WifiOff,null,tint=AliflixAccentSecondary,modifier=Modifier.size(18.dp))
                            Text(
                                state.connectionDetail.ifBlank {
                                    when (state.phase) {
                                        "Reply unavailable" -> "Unavailable"
                                        "Try again later" -> "Try again later"
                                        else -> "Disconnected"
                                    }
                                },
                                color=AliflixContentPrimary,fontSize=13.sp,lineHeight=18.sp,modifier=Modifier.weight(1f),
                            )
                            TextButton(onClick={
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                if(state.lines.any{it.role=="user"})session.retryLastMessage() else onStart()
                            }) { Text("Retry",color=AliflixAccentSecondary,fontWeight=FontWeight.SemiBold) }
                        }
                    }
                }
                Row(Modifier.fillMaxWidth().padding(top=if(compactComposer)4.dp else 10.dp,bottom=if(compactComposer)4.dp else 8.dp),verticalAlignment=Alignment.Bottom,horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                    OutlinedTextField(value=draft,onValueChange={draft=if(it.text.length<=1600)it else it.copy(text=it.text.take(1600))},modifier=Modifier.weight(1f).focusRequester(composerFocus).testTag("talk-composer").playerMeasured("player-full-input"),
                        placeholder={Text("Message Aliflix",fontSize=14.sp)},singleLine=compactComposer,maxLines=if(compactComposer)1 else 5,shape=RoundedCornerShape(24.dp),
                        keyboardOptions=KeyboardOptions(imeAction=ImeAction.Send),keyboardActions=KeyboardActions(onSend={send()}),
                        colors=AliflixSurfaceDefaults.textFieldColors())
                    val stop=talkShowsResponseProgress(state.sending,state.answerComplete)&&draft.text.isBlank()
                    IconButton(onClick={if(stop)session.stopAnswer()else send()},enabled=stop||draft.text.isNotBlank(),modifier=Modifier.size(48.dp).clip(CircleShape).background(AliflixAccentSecondary.copy(alpha=if(!stop&&draft.text.isBlank()).12f else .85f)).testTag("talk-send").playerMeasured("player-full-send")) {
                        Icon(if(stop)Icons.Rounded.Stop else Icons.Rounded.ArrowUpward,if(stop)"Stop response" else "Send message",tint=if(!stop&&draft.text.isBlank())AliflixContentTertiary else AliflixBackgroundBase)
                    }
                }
            } else {
                val hasCards=state.cards.visible.isNotEmpty()
                val manyCards=state.cards.visible.size>=7
                Box(anchor(Modifier.fillMaxWidth().weight(if(hasCards)1f else .56f).then(if(hasCards)Modifier.heightIn(min=if(manyCards)84.dp else 96.dp) else Modifier)),contentAlignment=Alignment.Center) {}
                if(!hasCards)Spacer(Modifier.fillMaxWidth().weight(.28f))
                TalkTitleCards(state.cards.visible,::openTitle,Modifier.padding(bottom=8.dp),motion=motion,focusedKey=state.spokenCardKey,onBounds={key,bounds->cardBounds[key]=bounds;if(com.aliflix.app.BuildConfig.DEBUG)session.debugCardBounds[key]=bounds})
                Row(Modifier.fillMaxWidth().padding(bottom=20.dp).testTag("talk-voice-controls"),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(16.dp,Alignment.CenterHorizontally)) {
                    if(state.phase=="Reply unavailable")AliflixIconButton(onClick=session::retryLastMessage,modifier=Modifier.size(52.dp)) {
                        Icon(Icons.Rounded.Refresh,"Retry recommendations",tint=AliflixAccentSecondary)
                    }
                    else if(idle)AliflixIconButton(onClick={haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove);(duplex?.retry ?: onStart)()},modifier=Modifier.size(52.dp)) { Icon(Icons.Rounded.Refresh,"Retry connection",tint=AliflixAccentSecondary) }
                    else AliflixIconButton(onClick={haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove);(duplex?.toggleMute ?: session::toggleMute)()},modifier=Modifier.size(52.dp).testTag("talk-mute-toggle").semantics { stateDescription=orbAppearance.label }) {
                        Icon(if(state.muted)Icons.Rounded.MicOff else Icons.Rounded.Mic,if(state.muted)"Unmute microphone" else "Mute microphone",tint=if(state.muted)AliflixAccentSecondary else AliflixContentPrimary)
                    }
                    if(duplex == null && (state.sending||state.phase=="Speaking")) {
                        AliflixIconButton(onClick={haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove);session.stopAnswer()},modifier=Modifier.size(52.dp).testTag("talk-voice-stop")) {
                            Icon(Icons.Rounded.Stop,"Stop",tint=AliflixAccentSecondary)
                        }
                    }
                }
            }
        }
        val compact=chatLayout
        val small=compact&&(state.lines.isNotEmpty()||keyboardOpen||compactComposer)
        val targetAnchor=if(small) chatCorner else orbAnchor
        val retainedChatAnchor=if(small) orbAnchor else chatCorner
        val flightAnchor=targetAnchor.takeIf { it.width>0f && it.height>0f }
            ?: retainedChatAnchor.takeIf { compact && it.width>0f && it.height>0f }
        if(flightAnchor!=null){
            val visible=state.cards.visible.take(24)
            val hasCards=visible.isNotEmpty()
            val cardsTop=if(!compact&&hasCards)visible.mapNotNull{cardBounds[it.key]?.top}.minOrNull() else null
            val safeAnchor=if(!compact&&hasCards&&cardsTop!=null) {
                val maxBottom=(cardsTop-with(density){10.dp.toPx()}).coerceAtLeast(flightAnchor.top+with(density){72.dp.toPx()})
                Rect(flightAnchor.left,flightAnchor.top,flightAnchor.right,minOf(flightAnchor.bottom,maxBottom))
            }else flightAnchor
            val base=if(compact)minOf(safeAnchor.width,safeAnchor.height)else minOf(safeAnchor.width*.86f,safeAnchor.height,with(density){320.dp.toPx()})
            val attentionKey=state.spokenCardKey?:visible.singleOrNull()?.key?.takeIf{state.phase=="Speaking"}
            val focus=visible.indexOfFirst{it.key==attentionKey}
            val focusedBounds=if(focus>=0)attentionKey?.let{cardBounds[it]}else null
            val intent=talkOrbIntent(state.phase,visible.size,focus)
            val diameter=if(!compact&&hasCards) {
                val manyCards=visible.size>=7
                val maxOrbDp=when {
                    manyCards && state.phase=="Thinking" -> 106.dp
                    manyCards -> 116.dp
                    state.phase=="Thinking" -> 132.dp
                    else -> 148.dp
                }
                val minOrbDp=if(manyCards)80.dp else 96.dp
                minOf(base*intent.scale,safeAnchor.height*.82f,with(density){maxOrbDp.toPx()}).coerceAtLeast(minOf(base,safeAnchor.height*.75f,with(density){minOrbDp.toPx()}))
            }else base*(if(compact)1f else intent.scale)
            val roam=if(small)0f else with(density){(if(compact)3f else if(hasCards)5f else 11f).dp.toPx()}
            val margin=diameter/2f+roam
            val desiredX=if(!compact&&focusedBounds!=null)safeAnchor.center.x+(focusedBounds.center.x-safeAnchor.center.x)*.72f else safeAnchor.left+safeAnchor.width*(if(compact).5f else intent.x)
            val desiredY=safeAnchor.top+safeAnchor.height*(if(compact).5f else intent.y)
            val x=desiredX.coerceIn(minOf(safeAnchor.center.x,safeAnchor.left+margin),maxOf(safeAnchor.center.x,safeAnchor.right-margin))-screenOrigin.x
            val y=desiredY.coerceIn(minOf(safeAnchor.center.y,safeAnchor.top+margin),maxOf(safeAnchor.center.y,safeAnchor.bottom-margin))-screenOrigin.y
            val panel=agentTasks||recent||privacy||voices
            val goal=if(panel)TalkOrbPose(screenSize.width-with(density){52.dp.toPx()},WindowInsets.systemBars.getTop(density)+with(density){104.dp.toPx()},with(density){42.dp.toPx()})else TalkOrbPose(x,y,diameter)
            val orbBounds=when {
                small&&!panel&&!chatCorner.isEmpty -> chatCorner.translate(-screenOrigin)
                !compact&&!panel&&hasCards&&safeAnchor.height>0f -> safeAnchor.translate(-screenOrigin)
                else -> null
            }
            TalkFloatingOrb(goal,if(panel)0f else roam,state.phase,duplex?.level ?: { session.state.value.level },motion,tracker,if(compact)"talk-chat-orb" else "talk-orb",if(panel||compact)null else focusedBounds?.center,
                activity=talkOrbActivity(state,keyboardOpen&&!state.sending),initialPose=initialOrbPose,haloReady=talkVoiceHaloReady(state),
                eyesClosed=!state.textMode && state.phase in setOf("Connecting","Reconnecting"),
                blinkOnConnect=!state.textMode && state.microphoneReady,
                motionBounds=orbBounds,
                emotionState=emotionState,
                userSpeaking=state.userSpeaking,
                prosody=duplex?.prosody ?: session::currentOutputProsody,
                externalBeat=activeBeat,
                externalBeatSeq=beatSeq,
                enableTactile=!panel && !compact)
        }
        if(recent||privacy||voices) ModalBottomSheet(onDismissRequest={recent=false;privacy=false;voices=false},containerColor=AliflixSurfaceDefaults.color(AliflixSurfaceLevel.Elevated)) {
            Column(Modifier.fillMaxWidth().padding(horizontal=22.dp).navigationBarsPadding().padding(bottom=20.dp)) {
                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                    Text(if(recent)"Recent chats" else if(voices)"Voice" else "Privacy",Modifier.weight(1f),color=AliflixContentPrimary,fontSize=22.sp,fontWeight=FontWeight.SemiBold)
                    AliflixIconButton(onClick={recent=false;privacy=false;voices=false}) { Icon(Icons.Rounded.Close,"Close panel",tint=AliflixContentSecondary) }
                    if(recent)AliflixIconButton(onClick={if(duplex!=null){duplex.switchToLive();session.newChat();session.setTextMode(true);recent=false}else{session.newChat();session.setTextMode(true);recent=false;onStart()}}) { Icon(Icons.Rounded.AddComment,"New chat",tint=AliflixAccentSecondary) }
                }
                if(recent) {
                    if(syncStatus.isNotBlank())TextButton(onClick={session.history.refresh()}) { Text(syncStatus,color=AliflixContentTertiary,fontSize=11.sp) }
                    LazyColumn(Modifier.heightIn(max=440.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
                        items(chats,key={it.id}) { chat ->
                            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                                AliflixSurface(onClick={if(duplex!=null)duplex.switchToLive();session.openChat(chat.id);recent=false},modifier=Modifier.weight(1f),shape=RoundedCornerShape(18.dp)) {
                                    Column(Modifier.padding(16.dp)) {
                                        Text(chat.title,color=AliflixContentPrimary,fontSize=15.sp,maxLines=2,overflow=TextOverflow.Ellipsis)
                                        Text(android.text.format.DateUtils.getRelativeTimeSpanString(chat.updatedAt,System.currentTimeMillis(),60000).toString(),color=AliflixContentTertiary,fontSize=11.sp,modifier=Modifier.padding(top=5.dp))
                                    }
                                }
                                AliflixIconButton(onClick={session.history.delete(chat.id)}) { Icon(Icons.Rounded.DeleteOutline,"Delete chat",tint=AliflixContentTertiary) }
                            }
                        }
                    }
                } else if(voices) VOICES.forEach { voice ->
                    TextButton(onClick={session.selectVoice(voice,reconnectLive=duplex==null);voices=false},modifier=Modifier.fillMaxWidth().heightIn(min=56.dp)) { Text(voice,Modifier.weight(1f),color=AliflixContentPrimary);if(state.voice==voice)Icon(Icons.Rounded.Check,"Selected",tint=AliflixAccentSecondary) }
                } else {
                    Row(Modifier.fillMaxWidth().heightIn(min=60.dp),verticalAlignment=Alignment.CenterVertically) { Text("Keep history",Modifier.weight(1f),color=AliflixContentPrimary);AliflixLiquidToggle(state.keepHistory,session::setHistory) }
                    TextButton(onClick={deleteHistory=true},modifier=Modifier.heightIn(min=48.dp)) { Icon(Icons.Rounded.DeleteOutline,null);Spacer(Modifier.width(8.dp));Text("Delete history") }
                }
            }
        }
        if(deleteHistory)AlertDialog(onDismissRequest={deleteHistory=false},title={Text("Delete history?")},
            confirmButton={TextButton(onClick={session.clearHistory();deleteHistory=false}){Text("Delete")}},dismissButton={TextButton(onClick={deleteHistory=false}){Text("Cancel")}})
    }
}
/** Native adaptation of Edu Calvo's Pixel Flow Field: sample once per word,
 * scatter into a coarse flow lattice, decay touch wakes, settle into readable
 * type. No bitmap reads, per-cell composables or object allocation per frame. */
@Composable
internal fun TalkPixelField(words: String, phase: String, level: () -> Float, motion: Boolean, modifier: Modifier = Modifier) {
    var size by remember { mutableStateOf(IntSize.Zero) }
    val field = remember(size, words) { if (size.width > 0 && size.height > 0) TalkParticleField(size.width, size.height, words) else null }
    val frame = remember { mutableLongStateOf(0) }
    val started = remember(field) { mutableLongStateOf(0) }
    var pointer by remember { mutableStateOf(Offset.Unspecified) }
    LaunchedEffect(field, motion) {
        if (motion && field != null) {
            var entering = true
            while (entering) withFrameNanos { now ->
                if (started.longValue == 0L) started.longValue = now
                frame.longValue = now
                entering = now - started.longValue < 1_200_000_000L
            }
            while (true) withInfiniteAnimationFrameNanos { now -> frame.longValue = now }
        }
    }
    Canvas(modifier.onSizeChanged { size = it }.semantics { contentDescription = words }
        .then(if (motion) Modifier.pointerInput(field) { detectDragGestures(onDragEnd = { pointer = Offset.Unspecified }, onDragCancel = { pointer = Offset.Unspecified }) { change, _ -> pointer = change.position } } else Modifier)) {
        val f = field ?: return@Canvas
        val elapsed = if (!motion) 100f else if (started.longValue == 0L) 0f
            else ((frame.longValue - started.longValue).coerceAtLeast(0) / 1_000_000_000f)
        f.draw(this, elapsed, level(), phase, pointer, motion)
    }
}

private class TalkParticleField(private val width: Int, private val height: Int, text: String) {
    private val step = max(11f, sqrt(width.toFloat() * height / 8192f))
    private val cols = (width / step).roundToInt().coerceIn(44, 96)
    private val rows = (height.toFloat() / width * cols).roundToInt().coerceAtMost(8192 / cols)
    private val count = cols * rows
    private val dx = width.toFloat() / cols; private val dy = height.toFloat() / rows
    private val cover = FloatArray(count)
    private val wakeX = FloatArray(count); private val wakeY = FloatArray(count)
    private val paths = Array(7) { Path() }
    private val nativePaths = Array(7) { paths[it].asAndroidPath() }
    private val waves = FloatArray(cols)
    private val rowWave = FloatArray(rows) { (1 - abs((it + .5f) * dy / height - .47f)).coerceAtLeast(0f) }
    private val colors = Array(7) { i -> androidx.compose.ui.graphics.lerp(Color(0xFF29213F), Color(0xFFE5D9FF), i / 6f) }
    private val flowCols = (cols + 3) / 4 + 1; private val flowRows = (rows + 3) / 4 + 1
    private val flowX = FloatArray(flowCols * flowRows); private val flowY = FloatArray(flowCols * flowRows)
    init {
        val bitmap = Bitmap.createBitmap(cols, rows, Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.WHITE; typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL); textAlign = Paint.Align.CENTER }
        val phrase = text.uppercase(Locale.ROOT).trim().take(32)
        val split = phrase.lastIndexOf(' ', phrase.length / 2 + 3)
        val lines = if (phrase.length > 13 && split > 0) listOf(phrase.substring(0, split), phrase.substring(split + 1)) else listOf(phrase)
        paint.textSize = cols * .14f
        val widest = lines.maxOf { paint.measureText(it) }.coerceAtLeast(1f)
        if (widest > cols * .86f) paint.textSize *= cols * .86f / widest
        val lineHeight = paint.textSize * 1.35f
        lines.forEachIndexed { i, line -> canvas.drawText(line, cols / 2f, rows * .47f + (i - (lines.size - 1) / 2f) * lineHeight, paint) }
        val pixels = IntArray(count); bitmap.getPixels(pixels, 0, cols, 0, 0, cols, rows)
        for (i in pixels.indices) cover[i] = android.graphics.Color.alpha(pixels[i]) / 255f
        bitmap.recycle()
    }
    fun draw(scope: androidx.compose.ui.graphics.drawscope.DrawScope, time: Float, level: Float, phase: String, pointer: Offset, motion: Boolean) = with(scope) {
        paths.forEach { it.reset() }
        val talking = phase == "Speaking"; val thinking = phase == "Thinking"
        val speed = if (thinking) .8f else .3f
        for (r in 0 until flowRows) for (c in 0 until flowCols) {
            val i = r * flowCols + c
            val angle = sin(c * .37f + time * speed) * 1.7f + cos(r * .29f - time * speed) * 1.5f
            flowX[i] = cos(angle) * (if (thinking) 13 else 7); flowY[i] = sin(angle) * (if (talking) 10 else 6)
        }
        for (c in 0 until cols) waves[c] = level * (if (talking) 12 else 6) * sin(c * .23f + time * 6)
        val reveal = if (motion) (1 - exp(-time * 2.5f)).coerceIn(0f, 1f) else 1f
        val spread = 1f - reveal
        for (r in 0 until rows) for (c in 0 until cols) {
            val i = r * cols + c; val coverage = cover[i]
            val homeX = (c + .5f) * dx; val homeY = (r + .5f) * dy
            val cell = (r / 4) * flowCols + c / 4
            if (motion && pointer.isSpecified) {
                val px = homeX - pointer.x; val py = homeY - pointer.y; val distance = px * px + py * py
                if (distance < 14_400f) { val strength = (1 - distance / 14_400f) * .08f; wakeX[i] += px * strength; wakeY[i] += py * strength }
            }
            wakeX[i] *= .92f; wakeY[i] *= .92f
            val calm = 1 - coverage * .94f
            val x = homeX + if (motion) flowX[cell] * calm + wakeX[i] + ((i * 73 % 199) - 99) * spread * 4 else 0f
            val wave = waves[c] * rowWave[r]
            val y = homeY + if (motion) flowY[cell] * calm + wakeY[i] + ((i * 37 % 151) - 75) * spread * 5 + wave else 0f
            if (x < 0 || y < 0 || x > width || y > height) continue
            val tier = if (coverage > .08f) (coverage * 5 + 1).toInt().coerceIn(1, 6) else 0
            val radius = min(dx, dy) * (if (tier == 0) .10f + level * .06f else .28f + coverage * .11f) * reveal
            nativePaths[tier].addRect(x - radius, y - radius, x + radius, y + radius, android.graphics.Path.Direction.CW)
        }
        for (i in paths.indices) drawPath(paths[i], colors[i])
    }
}

/** Carries the same speech envelope and animation clock between listening and speaking. */
@Composable internal fun TalkLiveOrb(
    phase: String,
    level: () -> Float,
    motion: Boolean,
    modifier: Modifier = Modifier,
    tracker: DiscoverTouchTracker = remember { DiscoverTouchTracker() },
    attention: Offset? = null,
    activity: TalkOrbActivity? = null,
    compactHalo: Boolean = false,
    haloReady: Boolean = true,
    playerThinking: Boolean = false,
    eyesClosed: Boolean = false,
    blinkOnConnect: Boolean = false,
    sceneFocus: Boolean = false,
    faceFloat: Boolean = true,
    emotionState: OrbEmotionState = OrbEmotionState(),
    userSpeaking: Boolean = false,
    prosody: () -> TalkVoiceProsody = { TalkVoiceProsody.SILENT },
    activeBeat: TalkOrbBeat = TalkOrbBeat.NONE,
    beatSeq: Int = 0,
    isPetted: Boolean = false,
) {
    val resolvedActivity = activity ?: talkOrbPhaseActivity(phase)
    val appearance = remember(activity, phase) { talkOrbAppearance(resolvedActivity) }
    val animate = motion && android.animation.ValueAnimator.areAnimatorsEnabled()
    val seconds = rememberMobileAnimationClock(animate)
    val discoverThinking = !playerThinking && resolvedActivity in setOf(TalkOrbActivity.THINK, TalkOrbActivity.RECALL, TalkOrbActivity.OBSERVE)
    val thinkingActive = playerThinking || discoverThinking
    val thoughtStart = remember(thinkingActive) { seconds.value }
    val currentLevel by rememberUpdatedState(level)
    val prosodyReader by rememberUpdatedState(prosody)
    var energy by remember { mutableFloatStateOf(0f) }
    var wavePhase by remember { mutableFloatStateOf(0f) }
    var beatStartedAt by remember { mutableFloatStateOf(-10f) }
    LaunchedEffect(beatSeq) {
        if (beatSeq > 0 && animate) {
            beatStartedAt = seconds.value
        }
    }

    val glow = animateFloatAsState(
        if (haloReady) .72f + .28f * appearance.glow else if (eyesClosed) .18f else 0f,
        tween(if (animate) 240 else 0),
        label = "orb-activity-light",
    )
    val flow = animateFloatAsState(appearance.flow, tween(if (animate) 320 else 0), label = "orb-activity-flow")
    val tilt = animateFloatAsState(
        if (sceneFocus) appearance.tilt * .35f else appearance.tilt,
        if (animate) tween(if (sceneFocus) 540 else 360, easing = FastOutSlowInEasing) else tween(0),
        label = "orb-attention-tilt",
    )

    LaunchedEffect(animate) {
        if (!animate) {
            energy = 0f
            return@LaunchedEffect
        }
        var previous = 0L
        while (true) withInfiniteAnimationFrameNanos { now ->
            if (previous != 0L) {
                val target = currentLevel().coerceIn(0f, 1f)
                val dt = ((now - previous) / 1_000_000_000f).coerceIn(0f, .05f)
                // Prompt onset, long soft release: fast syllables remain visible
                // while the light never collapses between phonemes.
                val tau = if (target > energy) .05f else .23f
                energy += (target - energy) * (1f - exp(-dt / tau))
                wavePhase += dt * (.48f + .68f * flow.value + 1.25f * energy)
            }
            previous = now
        }
    }

    Box(
        modifier.semantics {
            contentDescription = "Aliflix voice: ${appearance.label}"
            stateDescription = appearance.label
        },
        contentAlignment = Alignment.Center,
    ) {
        TalkOrbHalo(
            compact = compactHalo,
            strength = { glow.value },
            speech = { if (animate) energy else currentLevel().coerceIn(0f, 1f) },
            phase = { if (animate) wavePhase else 0f },
        )
        DiscoverLiveOrb(
            tracker = tracker,
            modifier = Modifier
                .fillMaxSize(.66f)
                .graphicsLayer {
                    val tSec = seconds.value
                    val thought = if (thinkingActive && animate) sin((tSec - thoughtStart) * 2f * PI.toFloat() / 3.8f) else 0f
                    // Natural asymmetric breathing rhythm: 38% inhale crest, 62% relaxed exhale.
                    val cycle = (tSec * 0.24f) % 1f
                    val asymmetricWave = if (cycle < 0.38f) {
                        sin((cycle / 0.38f) * PI.toFloat() - PI.toFloat() / 2f)
                    } else {
                        cos(((cycle - 0.38f) / 0.62f) * PI.toFloat())
                    }
                    val breath = if (animate) appearance.breath * asymmetricWave else 0f
                    scaleX = 1f + breath + energy * .012f + thought * .007f
                    scaleY = 1f + breath - energy * .004f - thought * .005f
                    rotationZ = tilt.value + thought * if (thinkingActive) 1.8f else 0f
                    val drift = if (faceFloat) sin(tSec * .95f) * .65f else 0f
                    translationY = if (animate) (drift + thought * if (thinkingActive) 1.2f else 0f).dp.toPx() else 0f
                },
            conversing = phase == "Speaking",
            voiceCompanion = true,
            voiceEnergy = { energy },
            attention = attention,
            expression = if (sceneFocus) appearance.face.copy(openness = .9f, asymmetry = 0f) else appearance.face,
            expressionAtFrame = if (animate) {
                {
                    val baseExpr = when {
                        sceneFocus -> appearance.face.copy(openness = .9f, asymmetry = 0f)
                        thinkingActive -> playerThinkingExpression(seconds.value - thoughtStart, resolvedActivity)
                        else -> appearance.face
                    }
                    val beatAge = if (beatStartedAt >= 0f) (seconds.value - beatStartedAt).coerceAtLeast(0f) else 99f
                    TalkOrbEmotionAnalyzer.composeExpression(
                        base = baseExpr,
                        emotionState = emotionState,
                        userSpeaking = userSpeaking,
                        speaking = phase == "Speaking",
                        prosody = prosodyReader(),
                        seconds = seconds.value,
                        activeBeat = activeBeat,
                        beatAgeSeconds = beatAge,
                        isPetted = isPetted,
                        motion = true,
                    )
                }
            } else null,
            phrasePauseAtFrame = if (animate) {
                { prosodyReader().phrasePause }
            } else null,
            motionEnabled = animate,
            eyesClosed = eyesClosed,
            blinkOnConnect = blinkOnConnect,
        )
    }
}
