package com.chatapp.android;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.Context;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.IBinder;
import android.provider.MediaStore;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextWatcher;
import android.text.method.HideReturnsTransformationMethod;
import android.text.method.PasswordTransformationMethod;
import android.util.Log;
import android.util.LruCache;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.Window;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.NumberPicker;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import androidx.lifecycle.LiveData;
import androidx.lifecycle.Observer;
import com.chatapp.android.crypto.DeviceIdentityManager;
import com.chatapp.android.crypto.DeviceTrustStore;
import com.chatapp.android.crypto.ConversationKeyManager;
import com.chatapp.android.crypto.MessageCrypto;
import com.chatapp.android.data.ChatRepository;
import com.chatapp.android.data.ConversationHistorySearch;
import com.chatapp.android.data.local.MessageOutboxEntity;
import com.chatapp.android.model.Models;
import com.chatapp.android.model.Session;
import com.chatapp.android.network.ApiClient;
import com.chatapp.android.realtime.RealtimeSocket;
import com.chatapp.android.storage.AttachmentDownloader;
import com.chatapp.android.storage.AttachmentTransfer;
import com.chatapp.android.storage.AvatarImageProcessor;
import com.chatapp.android.storage.ProfileAvatarCache;
import com.chatapp.android.storage.SecureSessionStore;
import com.chatapp.android.storage.ConversationKeyStore;
import java.io.File;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Single-activity local-demo client. The screen is intentionally implemented with platform
 * widgets so it remains easy to open, inspect and demo in a stock Android emulator.
 */
@SuppressLint("SetTextI18n") // This coursework build intentionally ships Vietnamese-only UI copy.
public final class MainActivity extends Activity {
    private static final String AUTH_DIAGNOSTIC_TAG = "ChatAppAuth";
    private static final String GLOBAL_SEARCH_CACHE_TAG = "global_search_cache";
    private static final String GLOBAL_SEARCH_REMOTE_TAG = "global_search_remote";
    private static final int PICK_FILE = 201;
    private static final int PICK_IMAGE = 202;
    private static final int TAKE_PHOTO = 203;
    private static final int CAMERA_PERMISSION = 204;
    private static final int PICK_AVATAR = 205;
    private static final int IME_CONTENT_GAP_DP = 16;
    private static final long SCREEN_TRANSITION_DURATION_MS = 240L;
    private static final String CAMERA_URI_STATE = "camera_uri";
    private static final String PENDING_EMAIL_VERIFICATION_STATE = "pending_email_verification";
    private static final DateTimeFormatter PROFILE_DATE_FORMAT =
            DateTimeFormatter.ofPattern("dd/MM/yyyy", Locale.forLanguageTag("vi-VN"));
    private static final DateTimeFormatter DEVICE_TIME_FORMAT =
            DateTimeFormatter.ofPattern("HH:mm · dd/MM/yyyy", Locale.forLanguageTag("vi-VN"));
    private static final DateTimeFormatter CHAT_DATE_FORMAT =
            DateTimeFormatter.ofPattern("dd/MM/yyyy", Locale.forLanguageTag("vi-VN"));
    private static final DateTimeFormatter CHAT_TIME_FORMAT =
            DateTimeFormatter.ofPattern("HH:mm", Locale.forLanguageTag("vi-VN"));

    private FrameLayout root;
    private String currentScreenIdentity;
    private int screenTransitionGeneration;
    private android.animation.Animator screenTransitionAnimator;
    private View screenTransitionOutgoing;
    private View screenTransitionTouchBlocker;
    private LinearLayout homeShell;
    private FrameLayout homePanelLayer;
    private LinearLayout homePanel;
    private LinearLayout homeSearchResults;
    private ImageButton homeToolbarAction;
    private LinearLayout homeChatsNav;
    private LinearLayout homeFriendsNav;
    private LinearLayout homeProfileNav;
    private android.animation.Animator homeTabAnimator;
    private View homeTabOutgoing;
    private View homeTabTouchBlocker;
    private int homeTabTransitionGeneration;
    private Tab currentHomeTab;
    private SecureSessionStore sessionStore;
    private DeviceIdentityManager identities;
    private DeviceTrustStore trustStore;
    private ApiClient api;
    private AttachmentTransfer attachmentTransfer;
    private AttachmentDownloader attachmentDownloader;
    private ConversationKeyStore conversationKeyStore;
    private ConversationKeyManager conversationKeys;
    private ChatRepository chatRepository;
    private ProfileAvatarCache profileAvatarCache;
    private RealtimeSocket realtime;
    private final ExecutorService cryptoIo = Executors.newSingleThreadExecutor();
    private final ExecutorService imagePreviewIo = Executors.newSingleThreadExecutor();
    private final LruCache<UUID, Bitmap> attachmentPreviewBitmaps = new LruCache<UUID, Bitmap>(
            Math.max(2048, (int) (Runtime.getRuntime().maxMemory() / 1024 / 16))) {
        @Override
        protected int sizeOf(UUID key, Bitmap bitmap) {
            return Math.max(1, bitmap.getByteCount() / 1024);
        }
    };
    private final Set<UUID> imagePreviewDownloads = new HashSet<>();
    private final Set<UUID> imagePreviewFailures = new HashSet<>();
    private final Set<UUID> imagePreviewOfflineFailures = new HashSet<>();
    private final Set<UUID> imagePreviewServerFailures = new HashSet<>();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private ConnectivityManager connectivityManager;
    private boolean networkCallbackRegistered;
    private boolean networkAvailable;
    private boolean activityResumed;
    private final ConnectivityManager.NetworkCallback networkCallback = new ConnectivityManager.NetworkCallback() {
        @Override
        public void onAvailable(Network network) {
            mainHandler.post(() -> refreshNetworkState(network));
        }

        @Override
        public void onCapabilitiesChanged(Network network, NetworkCapabilities capabilities) {
            mainHandler.post(() -> applyNetworkState(capabilities));
        }

        @Override
        public void onLost(Network network) {
            mainHandler.post(MainActivity.this::refreshActiveNetworkState);
        }
    };
    private final Set<UUID> promptedPendingSyncDevices = new HashSet<>();
    private final Set<UUID> syncingPendingDevices = new HashSet<>();
    private final Set<String> refreshedStaleOutboxVersions = new HashSet<>();
    private boolean pendingSyncCheckInFlight;
    private final Runnable pendingSyncPoll = new Runnable() {
        @Override
        public void run() {
            if (session == null) return;
            checkPendingDeviceSyncRequests();
            mainHandler.postDelayed(this, 15000);
        }
    };

    private DeviceIdentityManager.DeviceIdentity identity;
    private Session session;
    private Models.Profile profile;
    private ProfileDestination avatarReturnDestination = ProfileDestination.OVERVIEW;
    private ProfileDestination phoneVerificationReturnDestination = ProfileDestination.PERSONAL_INFO;
    private final java.util.ArrayDeque<ProfileDestination> profileDestinationHistory = new java.util.ArrayDeque<>();
    private Bitmap ownAvatarBitmap;
    private String ownAvatarBitmapAccountId;
    private String ownAvatarBitmapVersion;
    private boolean ownAvatarBitmapNeedsVersioning;
    private boolean avatarUploadInProgress;
    private Models.Conversation selectedConversation;
    private ProfileDestination profileDestination;
    private LiveData<Models.Profile> profileDestinationSource;
    private Observer<Models.Profile> profileDestinationObserver;
    private AuthScreen authScreen;
    private EditText globalSearchField;
    private LinearLayout messageColumn;
    private TextView chatStatus;
    private ScrollView conversationSearchScroll;
    private ListView conversationTimelineView;
    private ConversationTimelineAdapter conversationTimelineAdapter;
    private final List<TimelineRow> conversationTimelineRows = new ArrayList<>();
    private View conversationComposer;
    private final List<DecryptedMessage> conversationMessages = new ArrayList<>();
    private final List<DecryptedMessage> pendingConversationMessages = new ArrayList<>();
    private final List<ConversationHistorySearch.Match> conversationSearchMessages = new ArrayList<>();
    private EditText conversationSearchField;
    private TextView conversationTitle;
    private ImageButton conversationSearchButton;
    private boolean conversationSearchActive;
    private boolean conversationSearchHistoryLoading;
    private boolean conversationSearchHistoryLoaded;
    private boolean conversationSearchHistoryPartial;
    private boolean conversationHistoryContextMode;
    private volatile int conversationViewGeneration;
    private int conversationSearchGeneration;
    private String conversationSearchQuery = "";
    private ConversationHistorySearch conversationHistorySearch;
    private Runnable pendingConversationSearch;
    private int conversationSearchPageIndex;
    private long conversationSearchScannedMessages;
    private int conversationSearchUnreadableMessages;
    private boolean conversationHistoryHasMore = true;
    private long conversationOlderAttemptedBefore;
    private long pendingConversationHighlightSequence;
    private final Map<UUID, UUID> chatSenderUsersByDevice = new LinkedHashMap<>();
    private long lastMessageSequence;
    private LiveData<List<Models.Conversation>> homeConversationsSource;
    private Observer<List<Models.Conversation>> homeConversationsObserver;
    private LiveData<List<Models.Friend>> homeFriendsSource;
    private Observer<List<Models.Friend>> homeFriendsObserver;
    private LiveData<List<Models.Friend>> homeIncomingFriendsSource;
    private Observer<List<Models.Friend>> homeIncomingFriendsObserver;
    private LiveData<Models.Profile> homeProfileSource;
    private Observer<Models.Profile> homeProfileObserver;
    private LiveData<List<Models.Conversation>> globalSearchConversationsSource;
    private Observer<List<Models.Conversation>> globalSearchConversationsObserver;
    private LiveData<List<Models.Friend>> globalSearchFriendsSource;
    private Observer<List<Models.Friend>> globalSearchFriendsObserver;
    private LiveData<List<Models.Friend>> globalSearchIncomingFriendsSource;
    private Observer<List<Models.Friend>> globalSearchIncomingFriendsObserver;
    private LiveData<List<Models.WireMessage>> conversationMessagesSource;
    private Observer<List<Models.WireMessage>> conversationMessagesObserver;
    private LiveData<List<MessageOutboxEntity>> conversationOutboxSource;
    private Observer<List<MessageOutboxEntity>> conversationOutboxObserver;
    private LinearLayout homeConversationList;
    private TextView homeConversationResult;
    private LinearLayout homeIncomingFriendList;
    private LinearLayout homeFriendList;
    private LinearLayout homeProfileContent;
    private TextView homeProfileLoading;
    private List<Models.Conversation> cachedHomeConversations;
    private android.animation.Animator chatFilterTransitionAnimator;
    private int chatFilterTransitionGeneration;
    private FrameLayout chatFilterIndicatorTrack;
    private View chatFilterIndicator;
    private android.animation.ValueAnimator chatFilterIndicatorAnimator;
    private int chatFilterIndicatorGeneration;
    private static final class HomeConversationRowBinding {
        final LinearLayout row;
        final TextView marker;
        final TextView title;
        final TextView preview;
        String previewMessageKey;
        String resolvedPreviewMessageKey;
        long previewSequence;
        long previewGeneration;
        boolean previewRequestPending;

        HomeConversationRowBinding(LinearLayout row, TextView marker, TextView title, TextView preview) {
            this.row = row;
            this.marker = marker;
            this.title = title;
            this.preview = preview;
        }
    }
    private final Map<String, HomeConversationRowBinding> homeConversationRows = new LinkedHashMap<>();
    private List<Models.Friend> cachedHomeFriends;
    private List<Models.Friend> cachedHomeIncomingFriends;
    private List<Models.Conversation> cachedGlobalSearchConversations;
    private List<Models.Friend> cachedGlobalSearchFriends;
    private List<Models.Friend> cachedGlobalSearchIncomingFriends;
    private String cachedGlobalRemoteSearchQuery = "";
    private List<Models.Profile> cachedGlobalRemoteSearchProfiles = List.of();
    private boolean cachedGlobalRemoteSearchComplete;
    private Models.Profile cachedHomeProfile;
    private String homeSyncAccountId;
    private boolean homeSyncAttemptFinished;
    private boolean homeSyncLastFailed;
    private boolean conversationOlderPageLoading;
    private long lastRenderedFirstSequence;
    private long lastRenderedLastSequence;
    private int lastRenderedPendingCount;
    private Uri pendingCameraUri;
    private String pendingEmailVerification;
    private boolean realtimeConnected;
    private ChatFilter chatFilter = ChatFilter.DIRECT;
    private String globalUserSearchQuery = "";
    private int userSearchRequestGeneration;
    private Runnable pendingUserSearch;
    private boolean outsideTapCandidate;
    private float outsideTapStartX;
    private float outsideTapStartY;
    private View outsideTapFocusedView;
    private IBinder outsideTapWindowToken;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setDecorFitsSystemWindows(false);
        getWindow().setStatusBarColor(getColor(R.color.canvas));
        getWindow().setNavigationBarColor(getColor(R.color.canvas));
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);
        setContentView(R.layout.activity_main);
        root = findViewById(R.id.app_root);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            int safeInsetTypes = WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout();
            int safeTop = insets.getInsets(safeInsetTypes).top;
            int bottomInset = insets.isVisible(WindowInsets.Type.ime())
                    ? insets.getInsets(WindowInsets.Type.ime()).bottom + Ui.dp(this, IME_CONTENT_GAP_DP)
                    : insets.getInsets(safeInsetTypes).bottom;
            view.setPadding(view.getPaddingLeft(), safeTop, view.getPaddingRight(), bottomInset);
            return insets;
        });
        root.requestApplyInsets();
        root.setFocusableInTouchMode(true);
        root.requestFocus();
        sessionStore = new SecureSessionStore(this);
        identities = new DeviceIdentityManager(this);
        trustStore = new DeviceTrustStore(this);
        conversationKeyStore = new ConversationKeyStore(this);
        api = new ApiClient(this, sessionStore);
        chatRepository = new ChatRepository(this, api);
        profileAvatarCache = new ProfileAvatarCache(this);
        conversationKeys = new ConversationKeyManager(api, identities, trustStore, conversationKeyStore);
        attachmentTransfer = new AttachmentTransfer(this, api, identities, conversationKeys);
        attachmentDownloader = new AttachmentDownloader(this, api, identities, conversationKeys);
        realtime = new RealtimeSocket();
        if (savedInstanceState != null && savedInstanceState.getString(CAMERA_URI_STATE) != null) {
            pendingCameraUri = Uri.parse(savedInstanceState.getString(CAMERA_URI_STATE));
        }
        if (savedInstanceState != null) {
            pendingEmailVerification = savedInstanceState.getString(PENDING_EMAIL_VERIFICATION_STATE);
        }

        try {
            identity = identities.getOrCreate();
            session = api.currentSessionOrNull();
            if (session != null && !session.deviceId().equals(identity.deviceId())) {
                api.clearSession();
                session = null;
            }
        } catch (Exception exception) {
            showFatalKeyError();
            return;
        }
        if (session == null) {
            showAuth(AuthScreen.LOGIN);
        } else {
            showHome(Tab.CHATS);
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        registerNetworkCallback();
    }

    @Override
    protected void onResume() {
        super.onResume();
        activityResumed = true;
        if (session != null) {
            connectRealtime();
            syncCurrentAccount();
            mainHandler.removeCallbacks(pendingSyncPoll);
            mainHandler.post(pendingSyncPoll);
        }
        retryUnavailableAttachmentPreviews();
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent event) {
        int action = event.getActionMasked();
        boolean dismissAfterDispatch = false;
        View focusedAtTouchDown = outsideTapFocusedView;
        IBinder windowTokenAtTouchDown = outsideTapWindowToken;

        if (action == MotionEvent.ACTION_DOWN) {
            outsideTapCandidate = false;
            outsideTapFocusedView = null;
            outsideTapWindowToken = null;
            View focused = getCurrentFocus();
            boolean authInputScreen = authScreen == AuthScreen.LOGIN || authScreen == AuthScreen.REGISTER
                    || authScreen == AuthScreen.RESET || authScreen == AuthScreen.VERIFY_EMAIL;
            boolean appSearchFocused = focused != null && focused == globalSearchField;
            float x = event.getRawX();
            float y = event.getRawY();
            if (focused instanceof EditText && (authInputScreen || appSearchFocused)
                    && !containsTouchTarget(root, x, y)) {
                outsideTapCandidate = true;
                outsideTapStartX = x;
                outsideTapStartY = y;
                outsideTapFocusedView = focused;
                outsideTapWindowToken = focused.getWindowToken();
            }
        } else if (action == MotionEvent.ACTION_MOVE && outsideTapCandidate) {
            float distance = (float) Math.hypot(
                    event.getRawX() - outsideTapStartX,
                    event.getRawY() - outsideTapStartY);
            if (distance > ViewConfiguration.get(this).getScaledTouchSlop()) {
                outsideTapCandidate = false;
            }
        } else if (action == MotionEvent.ACTION_UP) {
            dismissAfterDispatch = outsideTapCandidate
                    && !containsTouchTarget(root, event.getRawX(), event.getRawY());
            focusedAtTouchDown = outsideTapFocusedView;
            windowTokenAtTouchDown = outsideTapWindowToken;
            outsideTapCandidate = false;
            outsideTapFocusedView = null;
            outsideTapWindowToken = null;
        } else if (action == MotionEvent.ACTION_CANCEL || action == MotionEvent.ACTION_POINTER_DOWN) {
            outsideTapCandidate = false;
            outsideTapFocusedView = null;
            outsideTapWindowToken = null;
        }

        boolean handled = super.dispatchTouchEvent(event);
        if (dismissAfterDispatch && focusedAtTouchDown != null) {
            focusedAtTouchDown.clearFocus();
            InputMethodManager inputMethodManager =
                    (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
            if (inputMethodManager != null && windowTokenAtTouchDown != null) {
                inputMethodManager.hideSoftInputFromWindow(windowTokenAtTouchDown, 0);
            }
            root.requestFocus();
        }
        return handled;
    }

    private boolean containsTouchTarget(View view, float x, float y) {
        if (view == null || view.getVisibility() != View.VISIBLE || !view.isShown()) {
            return false;
        }
        if (view instanceof EditText && containsPoint(view, x, y)) {
            return true;
        }
        if (view instanceof ViewGroup group) {
            for (int index = 0; index < group.getChildCount(); index++) {
                if (containsTouchTarget(group.getChildAt(index), x, y)) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean containsPoint(View view, float x, float y) {
        int[] location = new int[2];
        view.getLocationOnScreen(location);
        return x >= location[0] && x < location[0] + view.getWidth()
                && y >= location[1] && y < location[1] + view.getHeight();
    }

    @Override
    protected void onPause() {
        activityResumed = false;
        realtimeConnected = false;
        mainHandler.removeCallbacks(pendingSyncPoll);
        super.onPause();
    }

    @Override
    protected void onStop() {
        unregisterNetworkCallback();
        super.onStop();
    }

    @SuppressLint("GestureBackNavigation")
    @Override
    @SuppressWarnings("deprecation") // Activity's Back callback remains the compatible API for minSdk 31.
    public void onBackPressed() {
        if (selectedConversation != null) {
            if (conversationSearchActive) {
                closeConversationSearch();
                return;
            }
            showHome(Tab.CHATS, ScreenDirection.BACK);
            return;
        }
        if (profileDestination != null) {
            navigateBackFromProfileDestination();
            return;
        }
        if (session == null && authScreen != null && authScreen != AuthScreen.LOGIN) {
            showAuth(AuthScreen.LOGIN, ScreenDirection.BACK);
            return;
        }
        super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        unregisterNetworkCallback();
        removeGlobalSearchCacheObservers();
        screenTransitionGeneration++;
        cancelHomeTabTransition();
        cancelConversationHistorySearch();
        conversationMessages.clear();
        conversationSearchMessages.clear();
        homeConversationRows.clear();
        attachmentPreviewBitmaps.evictAll();
        imagePreviewDownloads.clear();
        imagePreviewFailures.clear();
        imagePreviewOfflineFailures.clear();
        imagePreviewServerFailures.clear();
        removeHomeDataObservers();
        removeConversationMessagesObserver();
        selectedConversation = null;
        if (screenTransitionAnimator != null) {
            screenTransitionAnimator.removeAllListeners();
            screenTransitionAnimator.cancel();
            screenTransitionAnimator = null;
        }
        cryptoIo.shutdownNow();
        imagePreviewIo.shutdownNow();
        attachmentTransfer.close();
        attachmentDownloader.close();
        realtime.close();
        api.close();
        chatRepository.close();
        super.onDestroy();
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        if (pendingCameraUri != null) {
            outState.putString(CAMERA_URI_STATE, pendingCameraUri.toString());
        }
        if (pendingEmailVerification != null) {
            outState.putString(PENDING_EMAIL_VERIFICATION_STATE, pendingEmailVerification);
        }
    }

    private ScreenSwap beginScreenSwap(String identity, ScreenDirection direction) {
        cancelHomeTabTransition();
        int generation = ++screenTransitionGeneration;
        if (screenTransitionAnimator != null) {
            screenTransitionAnimator.removeAllListeners();
            screenTransitionAnimator.cancel();
            screenTransitionAnimator = null;
        }
        if (screenTransitionOutgoing != null && screenTransitionOutgoing.getParent() == root) {
            root.removeView(screenTransitionOutgoing);
        }
        screenTransitionOutgoing = null;
        if (screenTransitionTouchBlocker != null && screenTransitionTouchBlocker.getParent() == root) {
            root.removeView(screenTransitionTouchBlocker);
        }
        screenTransitionTouchBlocker = null;

        View outgoing = root.getChildCount() == 0 ? null : root.getChildAt(0);
        if (outgoing != null) outgoing.setTranslationX(0f);
        boolean animate = outgoing != null
                && !identity.equals(currentScreenIdentity)
                && direction != ScreenDirection.NONE;
        if (animate) {
            View focused = getCurrentFocus();
            if (focused != null) {
                InputMethodManager input = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
                if (input != null) input.hideSoftInputFromWindow(focused.getWindowToken(), 0);
                focused.clearFocus();
            }
        }
        root.removeAllViews();
        currentScreenIdentity = identity;
        return new ScreenSwap(outgoing, direction, generation, animate);
    }

    private void cancelHomeTabTransition() {
        homeTabTransitionGeneration++;
        if (homeTabAnimator != null) {
            homeTabAnimator.removeAllListeners();
            homeTabAnimator.cancel();
            homeTabAnimator = null;
        }
        if (homeTabOutgoing != null && homePanelLayer != null
                && homeTabOutgoing.getParent() == homePanelLayer) {
            homePanelLayer.removeView(homeTabOutgoing);
        }
        homeTabOutgoing = null;
        if (homeTabTouchBlocker != null && homePanelLayer != null
                && homeTabTouchBlocker.getParent() == homePanelLayer) {
            homePanelLayer.removeView(homeTabTouchBlocker);
        }
        homeTabTouchBlocker = null;
        if (homePanel != null) {
            homePanel.setTranslationX(0f);
            homePanel.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_AUTO);
        }
    }

    private void finishScreenSwap(ScreenSwap swap) {
        if (!swap.animate || swap.outgoing == null || swap.generation != screenTransitionGeneration
                || root.getChildCount() == 0) {
            return;
        }
        View incoming = root.getChildAt(0);
        int width = root.getWidth() > 0 ? root.getWidth() : getResources().getDisplayMetrics().widthPixels;
        float distance = Math.max(1, width);
        float incomingStart = swap.direction == ScreenDirection.BACK ? -distance : distance;
        float outgoingEnd = -incomingStart;
        incoming.setTranslationX(incomingStart);

        FrameLayout.LayoutParams screenLayout = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        swap.outgoing.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        root.addView(swap.outgoing, screenLayout);
        View touchBlocker = new View(this);
        touchBlocker.setBackgroundColor(Color.TRANSPARENT);
        touchBlocker.setClickable(true);
        touchBlocker.setFocusable(false);
        touchBlocker.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        touchBlocker.setOnTouchListener((view, event) -> true);
        root.addView(touchBlocker, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        screenTransitionOutgoing = swap.outgoing;
        screenTransitionTouchBlocker = touchBlocker;

        android.animation.AnimatorSet animator = new android.animation.AnimatorSet();
        animator.playTogether(
                android.animation.ObjectAnimator.ofFloat(incoming, View.TRANSLATION_X, incomingStart, 0f),
                android.animation.ObjectAnimator.ofFloat(swap.outgoing, View.TRANSLATION_X, 0f, outgoingEnd));
        animator.setDuration(SCREEN_TRANSITION_DURATION_MS);
        animator.setInterpolator(new android.view.animation.DecelerateInterpolator(1.4f));
        animator.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(android.animation.Animator animation) {
                if (swap.generation != screenTransitionGeneration) return;
                if (swap.outgoing.getParent() == root) root.removeView(swap.outgoing);
                if (touchBlocker.getParent() == root) root.removeView(touchBlocker);
                incoming.setTranslationX(0f);
                swap.outgoing.setTranslationX(0f);
                screenTransitionOutgoing = null;
                screenTransitionTouchBlocker = null;
                screenTransitionAnimator = null;
            }
        });
        screenTransitionAnimator = animator;
        animator.start();
    }

    private ScreenDirection directionForHomeTab(Tab destination) {
        if (currentHomeTab == null || destination == currentHomeTab) return ScreenDirection.FORWARD;
        return destination.ordinal() < currentHomeTab.ordinal()
                ? ScreenDirection.BACK : ScreenDirection.FORWARD;
    }

    private void showFatalKeyError() {
        ScreenSwap swap = beginScreenSwap("fatal", ScreenDirection.FORWARD);
        globalSearchField = null;
        LinearLayout panel = Ui.column(this, 24);
        panel.setPadding(Ui.dp(this, 24), Ui.dp(this, 48), Ui.dp(this, 24), Ui.dp(this, 24));
        showToast("Không thể khởi tạo khóa bảo mật trên thiết bị.");
        panel.addView(Ui.body(this,
                "Khoá riêng phải nằm trong Android Keystore. Hãy dùng emulator có API 31 trở lên và thử mở lại ứng dụng."));
        root.addView(panel, Ui.match());
        finishScreenSwap(swap);
    }

    private void showAuth(AuthScreen screen) {
        ScreenDirection direction = screen == AuthScreen.LOGIN
                && authScreen != null && authScreen != AuthScreen.LOGIN
                ? ScreenDirection.BACK : ScreenDirection.FORWARD;
        showAuth(screen, direction);
    }

    private void showAuth(AuthScreen screen, ScreenDirection direction) {
        homeConversationRows.clear();
        ScreenSwap swap = beginScreenSwap("auth:" + screen.name(), direction);
        userSearchRequestGeneration++;
        if (pendingUserSearch != null) {
            mainHandler.removeCallbacks(pendingUserSearch);
            pendingUserSearch = null;
        }
        globalSearchField = null;
        profileDestination = null;
        authScreen = screen;
        selectedConversation = null;
        ScrollView scroll = new ScrollView(this);
        hideScrollbars(scroll);
        scroll.setFillViewport(true);
        scroll.setClipToPadding(false);
        LinearLayout content = Ui.column(this, 0);
        scroll.addView(content, Ui.matchWidthWrap());

        content.setGravity(Gravity.CENTER_HORIZONTAL);
        content.setPadding(Ui.dp(this, 28), Ui.dp(this, 128), Ui.dp(this, 28), Ui.dp(this, 24));
        if (screen == AuthScreen.LOGIN) {
            showAuthHeader(content, "Đăng nhập", 0);
            showLoginForm(content);
        } else if (screen == AuthScreen.REGISTER) {
            showAuthHeader(content, "Đăng ký", 0);
            showRegisterForm(content);
        } else if (screen == AuthScreen.RESET) {
            showAuthHeader(content, "Quên mật khẩu", 0);
            showResetForm(content);
        } else {
            showAuthHeader(content, "Xác thực email", 0);
            showEmailVerificationForm(content);
        }
        root.addView(scroll, Ui.match());
        finishScreenSwap(swap);
    }

    private void showAuthHeader(LinearLayout content, String title, int titleTopSpacingDp) {
        ImageView logo = Ui.authLogo(this);
        content.addView(logo, new LinearLayout.LayoutParams(Ui.dp(this, 96), Ui.dp(this, 96)));

        TextView heading = Ui.title(this, title);
        heading.setTextSize(32);
        heading.setTextColor(getColor(R.color.muted_ink));
        heading.setTypeface(android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL));
        heading.setGravity(Gravity.CENTER);
        content.addView(heading, Ui.marginTop(this, Ui.wrap(), titleTopSpacingDp));
    }

    private AuthPasswordField createAuthPasswordField(String hint) {
        EditText input = Ui.authInput(this, hint,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        input.setId(View.generateViewId());
        input.setPadding(Ui.dp(this, 16), Ui.dp(this, 8), Ui.dp(this, 60), Ui.dp(this, 8));

        FrameLayout container = new FrameLayout(this);
        container.addView(input, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        ImageButton toggle = new ImageButton(this);
        toggle.setImageResource(R.drawable.ic_visibility);
        toggle.setContentDescription("Hiện mật khẩu");
        toggle.setBackgroundResource(R.drawable.bg_auth_toggle);
        toggle.setBackgroundTintList(null);
        toggle.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        toggle.setFocusable(true);
        toggle.setFocusableInTouchMode(false);
        FrameLayout.LayoutParams toggleParams = new FrameLayout.LayoutParams(
                Ui.dp(this, 48), Ui.dp(this, 48), Gravity.END | Gravity.CENTER_VERTICAL);
        toggleParams.setMarginEnd(Ui.dp(this, 4));
        container.addView(toggle, toggleParams);

        boolean[] passwordVisible = {false};
        toggle.setOnClickListener(view -> {
            boolean showPassword = !passwordVisible[0];
            int selectionStart = input.getSelectionStart();
            int selectionEnd = input.getSelectionEnd();
            input.setTransformationMethod(showPassword
                    ? HideReturnsTransformationMethod.getInstance()
                    : PasswordTransformationMethod.getInstance());
            int textLength = input.length();
            if (selectionStart >= 0 && selectionEnd >= 0) {
                input.setSelection(Math.min(selectionStart, textLength), Math.min(selectionEnd, textLength));
            }
            passwordVisible[0] = showPassword;
            toggle.setImageResource(showPassword ? R.drawable.ic_visibility_off : R.drawable.ic_visibility);
            toggle.setContentDescription(showPassword ? "Ẩn mật khẩu" : "Hiện mật khẩu");
            toggle.setSelected(showPassword);
            input.requestFocus();
            InputMethodManager inputMethodManager =
                    (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
            if (inputMethodManager != null) {
                inputMethodManager.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT);
            }
        });
        return new AuthPasswordField(input, container);
    }

    private void showLoginForm(LinearLayout content) {
        EditText identifier = Ui.authInput(this, "Nhập email hoặc số điện thoại",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS);
        identifier.setId(View.generateViewId());
        identifier.setAutofillHints(View.AUTOFILL_HINT_USERNAME);
        AuthPasswordField passwordField = createAuthPasswordField("Nhập mật khẩu của bạn");
        EditText password = passwordField.input;
        password.setAutofillHints(View.AUTOFILL_HINT_PASSWORD);
        TextView identifierLabel = Ui.fieldLabel(this, "Email hoặc số điện thoại");
        identifierLabel.setLabelFor(identifier.getId());
        TextView passwordLabel = Ui.fieldLabel(this, "Mật khẩu");
        passwordLabel.setLabelFor(password.getId());
        Button signIn = Ui.authPrimaryButton(this, "Đăng nhập");
        signIn.setMinHeight(Ui.dp(this, 56));
        TextView deviceApprovalNotice = Ui.muted(this, "");
        deviceApprovalNotice.setVisibility(View.GONE);

        content.addView(identifierLabel, Ui.marginTop(this, Ui.matchWidthWrap(), 48));
        content.addView(identifier, Ui.marginTop(this, Ui.matchWidthWrap(), 8));
        content.addView(passwordLabel, Ui.marginTop(this, Ui.matchWidthWrap(), 8));
        content.addView(passwordField.container, Ui.marginTop(this, Ui.matchWidthWrap(), 8));
        content.addView(signIn, Ui.marginTop(this, Ui.matchWidthWrap(), 16));
        content.addView(deviceApprovalNotice, Ui.marginTop(this, Ui.matchWidthWrap(), 10));

        LinearLayout registerRow = Ui.row(this, 0);
        registerRow.setGravity(Gravity.CENTER);
        TextView registerPrompt = Ui.body(this, "Chưa có tài khoản? ");
        registerPrompt.setTextSize(16);
        registerPrompt.setTypeface(android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL));
        Button register = Ui.authLinkButton(this, "Đăng ký");
        registerRow.addView(registerPrompt, Ui.wrap());
        registerRow.addView(register, Ui.wrap());
        content.addView(registerRow, Ui.marginTop(this, Ui.matchWidthWrap(), 16));

        Button reset = Ui.authLinkButton(this, "Quên mật khẩu");
        content.addView(reset, Ui.wrap());
        signIn.setOnClickListener(view -> {
            String identifierValue = identifier.getText().toString().trim();
            String passwordValue = password.getText().toString();
            if (identifierValue.isEmpty() || passwordValue.isEmpty()) {
                showToast("Nhập email hoặc số điện thoại và mật khẩu.");
                return;
            }
            setLoading(signIn, true, "Đang đăng nhập…");
            api.login(identifierValue, passwordValue, identity, identities.defaultDeviceLabel(), new ApiClient.Callback<>() {
                @Override
                public void onSuccess(Session newSession) {
                    finishSignIn(newSession, signIn);
                }

                @Override
                public void onFailure(ApiClient.ApiFailure failure) {
                    setLoading(signIn, false, "Đăng nhập");
                    if ("EMAIL_VERIFICATION_REQUIRED".equals(failure.code()) && identifierValue.contains("@")) {
                        pendingEmailVerification = identifierValue;
                        showAuth(AuthScreen.VERIFY_EMAIL);
                    } else if ("DEVICE_SYNC_APPROVAL_REQUIRED".equals(failure.code())) {
                        deviceApprovalNotice.setText("Thiết bị này đang chờ một thiết bị bạn đã đăng nhập duyệt đồng bộ khóa. "
                                + "Hãy mở tab Hồ sơ trên thiết bị cũ để chấp nhận hoặc từ chối yêu cầu. "
                                + "Sau khi đồng ý, đăng nhập lại tại đây.");
                        deviceApprovalNotice.setVisibility(View.VISIBLE);
                        showToast("Thiết bị mới đang chờ xác nhận đồng bộ.");
                    } else {
                        showFailureToast(failure);
                    }
                }
            });
        });
        register.setOnClickListener(view -> showAuth(AuthScreen.REGISTER));
        reset.setOnClickListener(view -> showAuth(AuthScreen.RESET));
    }

    private void showRegisterForm(LinearLayout content) {
        EditText displayName = Ui.authInput(this, "Nhập tên hiển thị", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS);
        displayName.setId(View.generateViewId());
        EditText handle = Ui.authInput(this, "Nhập tên người dùng", InputType.TYPE_CLASS_TEXT);
        handle.setId(View.generateViewId());
        EditText email = Ui.authInput(this, "Nhập email",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS);
        email.setId(View.generateViewId());
        AuthPasswordField passwordField = createAuthPasswordField("Nhập mật khẩu");
        EditText password = passwordField.input;
        AuthPasswordField confirmationField = createAuthPasswordField("Nhập lại mật khẩu");
        EditText confirmation = confirmationField.input;
        TextView displayNameLabel = Ui.fieldLabel(this, "Tên hiển thị");
        displayNameLabel.setLabelFor(displayName.getId());
        TextView handleLabel = Ui.fieldLabel(this, "Tên người dùng");
        handleLabel.setLabelFor(handle.getId());
        TextView emailLabel = Ui.fieldLabel(this, "Email");
        emailLabel.setLabelFor(email.getId());
        TextView passwordLabel = Ui.fieldLabel(this, "Mật khẩu");
        passwordLabel.setLabelFor(password.getId());
        TextView confirmationLabel = Ui.fieldLabel(this, "Nhập lại mật khẩu");
        confirmationLabel.setLabelFor(confirmation.getId());
        Button register = Ui.authPrimaryButton(this, "Tạo tài khoản");
        register.setMinHeight(Ui.dp(this, 56));
        TextView backPrompt = Ui.body(this, "Đã có tài khoản? ");
        backPrompt.setTextSize(16);
        backPrompt.setTypeface(android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL));
        Button back = Ui.authLinkButton(this, "Đăng nhập");
        content.addView(displayNameLabel, Ui.marginTop(this, Ui.matchWidthWrap(), 48));
        content.addView(displayName, Ui.marginTop(this, Ui.matchWidthWrap(), 8));
        content.addView(handleLabel, Ui.marginTop(this, Ui.matchWidthWrap(), 8));
        content.addView(handle, Ui.marginTop(this, Ui.matchWidthWrap(), 8));
        content.addView(emailLabel, Ui.marginTop(this, Ui.matchWidthWrap(), 8));
        content.addView(email, Ui.marginTop(this, Ui.matchWidthWrap(), 8));
        content.addView(passwordLabel, Ui.marginTop(this, Ui.matchWidthWrap(), 8));
        content.addView(passwordField.container, Ui.marginTop(this, Ui.matchWidthWrap(), 8));
        content.addView(confirmationLabel, Ui.marginTop(this, Ui.matchWidthWrap(), 8));
        content.addView(confirmationField.container, Ui.marginTop(this, Ui.matchWidthWrap(), 8));
        content.addView(register, Ui.marginTop(this, Ui.matchWidthWrap(), 16));
        LinearLayout backRow = Ui.row(this, 0);
        backRow.setGravity(Gravity.CENTER);
        backRow.addView(backPrompt, Ui.wrap());
        backRow.addView(back, Ui.wrap());
        content.addView(backRow, Ui.marginTop(this, Ui.matchWidthWrap(), 16));
        register.setOnClickListener(view -> {
            String nameValue = displayName.getText().toString().trim();
            String handleValue = handle.getText().toString().trim();
            String emailValue = email.getText().toString().trim();
            String passwordValue = password.getText().toString();
            if (nameValue.isEmpty() || handleValue.isEmpty() || emailValue.isEmpty()) {
                showToast("Điền tên, tên người dùng và email.");
                return;
            }
            if (!handleValue.matches("[A-Za-z0-9_]{3,32}")) {
                showToast("Tên người dùng cần 3–32 chữ, số hoặc dấu gạch dưới.");
                return;
            }
            if (passwordValue.length() < 12) {
                showToast("Mật khẩu cần ít nhất 12 ký tự.");
                return;
            }
            if (!passwordValue.equals(confirmation.getText().toString())) {
                showToast("Hai mật khẩu chưa giống nhau.");
                return;
            }
            setLoading(register, true, "Đang tạo tài khoản…");
            api.register(emailValue, handleValue, nameValue, passwordValue, identity, identities.defaultDeviceLabel(),
                    new ApiClient.Callback<>() {
                        @Override
                        public void onSuccess(Models.EmailVerificationPending pending) {
                            setLoading(register, false, "Tạo tài khoản");
                            pendingEmailVerification = pending.email;
                            showAuth(AuthScreen.VERIFY_EMAIL);
                        }

                        @Override
                        public void onFailure(ApiClient.ApiFailure failure) {
                            setLoading(register, false, "Tạo tài khoản");
                            showFailureToast(failure);
                        }
                    });
        });
        back.setOnClickListener(view -> showAuth(AuthScreen.LOGIN));
    }

    private void showEmailVerificationForm(LinearLayout content) {
        if (pendingEmailVerification == null || pendingEmailVerification.isBlank()) {
            showToast("Không tìm thấy email chờ xác thực.");
            Button back = Ui.authLinkButton(this, "Quay lại đăng nhập");
            content.addView(back, Ui.marginTop(this, Ui.wrap(), 16));
            back.setOnClickListener(view -> showAuth(AuthScreen.LOGIN));
            return;
        }
        TextView sentTo = Ui.body(this, "Mã gồm 6 chữ số đã được gửi tới " + pendingEmailVerification + ".");
        sentTo.setGravity(Gravity.CENTER);

        TextView codeLabel = Ui.fieldLabel(this, "Mã xác thực email");
        FrameLayout codeField = new FrameLayout(this);
        EditText code = createEmailOtpCodeInput(codeField);
        codeLabel.setLabelFor(code.getId());

        Button verify = Ui.authPrimaryButton(this, "Xác thực email");
        verify.setMinHeight(Ui.dp(this, 56));
        Button resend = Ui.authLinkButton(this, "Gửi lại mã");
        Button back = Ui.authLinkButton(this, "Quay lại đăng nhập");

        LinearLayout resendRow = Ui.row(this, 0);
        resendRow.setGravity(Gravity.CENTER);
        TextView resendPrompt = Ui.body(this, "Chưa nhận được mã? ");
        resendPrompt.setTextSize(16);
        resendPrompt.setTypeface(android.graphics.Typeface.create(
                "sans-serif", android.graphics.Typeface.NORMAL));
        resendRow.addView(resendPrompt, Ui.wrap());
        resendRow.addView(resend, Ui.wrap());

        content.addView(sentTo, Ui.marginTop(this, Ui.matchWidthWrap(), 24));
        content.addView(codeLabel, Ui.marginTop(this, Ui.matchWidthWrap(), 32));
        content.addView(codeField, Ui.marginTop(this, Ui.matchWidthWrap(), 8));
        content.addView(verify, Ui.marginTop(this, Ui.matchWidthWrap(), 16));
        content.addView(resendRow, Ui.marginTop(this, Ui.matchWidthWrap(), 16));
        content.addView(back, Ui.marginTop(this, Ui.wrap(), 8));

        code.setOnEditorActionListener((view, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                verify.performClick();
                return true;
            }
            return false;
        });
        verify.setOnClickListener(view -> {
            String value = code.getText().toString().trim();
            if (!value.matches("[0-9]{6}")) {
                showToast("Nhập mã OTP gồm 6 chữ số.");
                return;
            }
            setLoading(verify, true, "Đang xác thực…");
            api.confirmEmailVerification(pendingEmailVerification, value, new ApiClient.Callback<>() {
                @Override
                public void onSuccess(Void ignored) {
                    showToast("Email đã xác thực. Hãy đăng nhập.");
                    showAuth(AuthScreen.LOGIN);
                }

                @Override
                public void onFailure(ApiClient.ApiFailure failure) {
                    setLoading(verify, false, "Xác thực email");
                    showFailureToast(failure);
                    handleAuthFailure(failure);
                }
            });
        });
        resend.setOnClickListener(view -> {
            setLoading(resend, true, "Đang gửi lại…");
            api.resendEmailVerification(pendingEmailVerification, new ApiClient.Callback<>() {
                @Override
                public void onSuccess(Void ignored) {
                    setLoading(resend, false, "Gửi lại mã email");
                    showToast("Nếu đang chờ xác thực, mã đã được gửi.");
                }

                @Override
                public void onFailure(ApiClient.ApiFailure failure) {
                    setLoading(resend, false, "Gửi lại mã email");
                    showFailureToast(failure);
                }
            });
        });
        back.setOnClickListener(view -> showAuth(AuthScreen.LOGIN));
    }

    private EditText createEmailOtpCodeInput(FrameLayout field) {
        final int codeLength = 6;
        LinearLayout cells = Ui.row(this, 0);
        cells.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        cells.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        TextView[] digits = new TextView[codeLength];

        for (int index = 0; index < codeLength; index++) {
            TextView digit = new TextView(this);
            digit.setGravity(Gravity.CENTER);
            digit.setTextColor(getColor(R.color.ink));
            digit.setTextSize(16);
            digit.setTypeface(android.graphics.Typeface.create(
                    "sans-serif", android.graphics.Typeface.NORMAL));
            digit.setBackgroundResource(R.drawable.bg_auth_otp_cell);

            LinearLayout.LayoutParams digitParams = new LinearLayout.LayoutParams(
                    0, Ui.dp(this, 56), 1f);
            if (index < codeLength - 1) {
                digitParams.setMarginEnd(Ui.dp(this, 8));
            }
            cells.addView(digit, digitParams);
            digits[index] = digit;
        }
        field.addView(cells, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 56)));

        EditText code = Ui.authInput(this, "Mã OTP gồm 6 chữ số", InputType.TYPE_CLASS_NUMBER);
        code.setId(View.generateViewId());
        code.setBackgroundColor(Color.TRANSPARENT);
        code.setBackgroundTintList(null);
        code.setPadding(0, 0, 0, 0);
        code.setGravity(Gravity.CENTER);
        code.setTextColor(Color.TRANSPARENT);
        code.setHintTextColor(Color.TRANSPARENT);
        code.setCursorVisible(false);
        code.setSingleLine(true);
        code.setImeOptions(EditorInfo.IME_ACTION_DONE);
        code.setFilters(new InputFilter[]{
                (source, start, end, dest, dstart, dend) -> {
                    StringBuilder accepted = new StringBuilder(end - start);
                    for (int index = start; index < end; index++) {
                        char character = source.charAt(index);
                        if (character >= '0' && character <= '9') {
                            accepted.append(character);
                        }
                    }
                    String filtered = accepted.toString();
                    return filtered.length() == end - start ? null : filtered;
                },
                new InputFilter.LengthFilter(codeLength)
        });
        field.addView(code, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 56)));

        Runnable updateCells = () -> {
            String value = code.getText().toString();
            int activeIndex = Math.min(value.length(), codeLength - 1);
            for (int index = 0; index < codeLength; index++) {
                digits[index].setText(index < value.length() ? value.substring(index, index + 1) : "");
                digits[index].setSelected(code.hasFocus() && index == activeIndex);
            }
        };
        code.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable editable) {
                updateCells.run();
            }
        });
        code.setOnFocusChangeListener((view, hasFocus) -> {
            updateCells.run();
            if (hasFocus) {
                Ui.requestSoftKeyboard(this, code);
            }
        });
        code.setOnClickListener(view -> {
            code.setSelection(code.length());
            updateCells.run();
        });
        updateCells.run();
        return code;
    }

    private void showResetForm(LinearLayout content) {
        EditText email = Ui.authInput(this, "Nhập email của tài khoản",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS);
        email.setId(View.generateViewId());
        TextView emailLabel = Ui.fieldLabel(this, "Email tài khoản");
        emailLabel.setLabelFor(email.getId());
        Button request = Ui.authPrimaryButton(this, "Gửi mã khôi phục");
        request.setMinHeight(Ui.dp(this, 56));
        LinearLayout confirmationSection = Ui.column(this, 0);
        confirmationSection.setVisibility(View.GONE);
        showResetConfirmation(confirmationSection, email);
        Button back = Ui.authLinkButton(this, "Quay lại đăng nhập");
        content.addView(emailLabel, Ui.marginTop(this, Ui.matchWidthWrap(), 48));
        content.addView(email, Ui.marginTop(this, Ui.matchWidthWrap(), 8));
        content.addView(request, Ui.marginTop(this, Ui.matchWidthWrap(), 16));
        content.addView(confirmationSection, Ui.marginTop(this, Ui.matchWidthWrap(), 16));
        content.addView(back, Ui.marginTop(this, Ui.wrap(), 16));
        request.setOnClickListener(view -> {
            if (email.getText().toString().trim().isEmpty()) {
                showToast("Nhập email trước khi khôi phục mật khẩu.");
                return;
            }
            setLoading(request, true, "Đang gửi yêu cầu…");
            api.requestPasswordReset(email.getText().toString().trim(), new ApiClient.Callback<>() {
                @Override
                public void onSuccess(Void ignored) {
                    setLoading(request, false, "Gửi mã khôi phục");
                    showToast("Nếu email tồn tại, mã khôi phục đã được gửi.");
                    confirmationSection.setVisibility(View.VISIBLE);
                    request.setEnabled(false);
                }

                @Override
                public void onFailure(ApiClient.ApiFailure failure) {
                    setLoading(request, false, "Gửi mã khôi phục");
                    showFailureToast(failure);
                }
            });
        });
        back.setOnClickListener(view -> showAuth(AuthScreen.LOGIN));
    }

    private void showResetConfirmation(LinearLayout content, EditText email) {
        EditText code = Ui.authInput(this, "Mã OTP gồm 6 chữ số", InputType.TYPE_CLASS_NUMBER);
        code.setId(View.generateViewId());
        code.setFilters(new InputFilter[]{new InputFilter.LengthFilter(6)});
        AuthPasswordField passwordField = createAuthPasswordField("Mật khẩu mới (tối thiểu 12 ký tự)");
        EditText password = passwordField.input;
        TextView codeLabel = Ui.fieldLabel(this, "Mã khôi phục gồm 6 chữ số");
        codeLabel.setLabelFor(code.getId());
        TextView passwordLabel = Ui.fieldLabel(this, "Mật khẩu mới");
        passwordLabel.setLabelFor(password.getId());
        Button confirm = Ui.authPrimaryButton(this, "Đặt mật khẩu mới");
        content.addView(codeLabel, Ui.matchWidthWrap());
        content.addView(code, Ui.marginTop(this, Ui.matchWidthWrap(), 8));
        content.addView(passwordLabel, Ui.marginTop(this, Ui.matchWidthWrap(), 8));
        content.addView(passwordField.container, Ui.marginTop(this, Ui.matchWidthWrap(), 8));
        content.addView(confirm, Ui.marginTop(this, Ui.matchWidthWrap(), 16));
        confirm.setOnClickListener(view -> {
            String value = code.getText().toString().trim();
            if (!value.matches("[0-9]{6}") || password.getText().length() < 12) {
                showToast("Nhập mã 6 số và mật khẩu mới từ 12 ký tự.");
                return;
            }
            setLoading(confirm, true, "Đang đổi mật khẩu…");
            api.confirmPasswordReset(email.getText().toString().trim(), value,
                    password.getText().toString(), new ApiClient.Callback<>() {
                @Override
                public void onSuccess(Void ignored) {
                showToast("Đã đổi mật khẩu. Hãy đăng nhập lại.");
                    showAuth(AuthScreen.LOGIN);
                }

                @Override
                public void onFailure(ApiClient.ApiFailure failure) {
                    setLoading(confirm, false, "Đặt mật khẩu mới");
                    showFailureToast(failure);
                }
            });
        });
    }

    private void finishSignIn(Session newSession, Button submitButton) {
        String failureStage = "device_id_check";
        try {
            if (!newSession.deviceId().equals(identity.deviceId())) {
                throw new IllegalStateException("Backend trả về một thiết bị không khớp với Android Keystore hiện tại.");
            }
            failureStage = "session_store";
            api.saveSession(newSession);
            session = newSession;
            failureStage = "activate_home";
            showToast("Đăng nhập thành công.");
            showHome(Tab.CHATS);
            failureStage = "realtime_connect";
            connectRealtime();
            syncCurrentAccount();
        } catch (Exception exception) {
            Log.e(AUTH_DIAGNOSTIC_TAG, "LOGIN_FINALIZATION_FAILED stage=" + failureStage
                    + " exceptionType=" + exception.getClass().getName());
            setLoading(submitButton, false, "Đăng nhập");
            showToast("Không thể lưu phiên đăng nhập. Hãy thử lại.");
        }
    }

    private void showHome(Tab tab) {
        ScreenDirection direction = (selectedConversation != null && tab == Tab.CHATS)
                || (profileDestination != null && tab == Tab.PROFILE)
                ? ScreenDirection.BACK : ScreenDirection.FORWARD;
        showHome(tab, direction);
    }

    private void showHome(Tab tab, ScreenDirection direction) {
        removeProfileDestinationObserver();
        removeHomeDataObservers();
        removeConversationMessagesObserver();
        if (hasActiveHomeShell()) {
            switchHomeTab(tab, direction);
            return;
        }
        ScreenSwap swap = beginScreenSwap("home:" + tab.name(), direction);
        userSearchRequestGeneration++;
        if (pendingUserSearch != null) {
            mainHandler.removeCallbacks(pendingUserSearch);
            pendingUserSearch = null;
        }
        globalUserSearchQuery = "";
        globalSearchField = null;
        authScreen = null;
        profileDestination = null;
        profileDestinationHistory.clear();
        selectedConversation = null;
        conversationHistoryContextMode = false;
        if (conversationSearchField != null) conversationSearchField.setText("");
        conversationSearchGeneration++;
        conversationSearchActive = false;
        conversationSearchHistoryLoading = false;
        conversationSearchHistoryLoaded = false;
        conversationSearchHistoryPartial = false;
        conversationSearchQuery = "";
        conversationMessages.clear();
        pendingConversationMessages.clear();
        conversationSearchMessages.clear();
        conversationTimelineRows.clear();
        chatSenderUsersByDevice.clear();
        conversationSearchField = null;
        conversationTitle = null;
        conversationSearchButton = null;
        chatStatus = null;
        messageColumn = null;
        conversationSearchScroll = null;
        conversationTimelineView = null;
        conversationTimelineAdapter = null;
        conversationComposer = null;
        currentHomeTab = tab;
        root.requestFocus();
        LinearLayout shell = Ui.column(this, 0);
        LinearLayout toolbar = Ui.row(this, 10);
        toolbar.setBackgroundResource(R.drawable.bg_chat_toolbar);
        toolbar.setPadding(Ui.dp(this, 16), Ui.dp(this, 8), Ui.dp(this, 12), Ui.dp(this, 8));
        EditText search = Ui.input(this, "Tìm kiếm",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_FILTER);
        globalSearchField = search;
        search.setSingleLine(true);
        search.setFilters(new InputFilter[] {new InputFilter.LengthFilter(254)});
        search.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        search.setText(globalUserSearchQuery);
        search.setContentDescription("Tìm kiếm người dùng theo tên, email hoặc số điện thoại");
        android.graphics.drawable.TransitionDrawable searchBackground =
                new android.graphics.drawable.TransitionDrawable(new android.graphics.drawable.Drawable[] {
                        new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT),
                        getDrawable(R.drawable.bg_input).mutate()
                });
        searchBackground.setCrossFadeEnabled(true);
        searchBackground.resetTransition();
        search.setBackground(searchBackground);
        search.setPadding(0, 0, 0, 0);
        search.setGravity(Gravity.CENTER_VERTICAL);
        search.setTextColor(Color.WHITE);
        search.setHintTextColor(getColor(R.color.chat_toolbar_hint));
        search.setFocusableInTouchMode(true);
        search.setShowSoftInputOnFocus(true);
        search.setBackgroundTintList(null);
        android.graphics.drawable.Drawable searchIcon = getDrawable(R.drawable.ic_search).mutate();
        searchIcon.setTint(Color.WHITE);
        int searchIconSize = Ui.dp(this, 24);
        searchIcon.setBounds(0, 0, searchIconSize, searchIconSize);
        search.setCompoundDrawables(searchIcon, null, null, null);
        search.setCompoundDrawablePadding(Ui.dp(this, 12));
        int[] searchIconColor = {Color.WHITE};
        android.animation.ValueAnimator[] searchStyleAnimator = {null};
        toolbar.addView(search, new LinearLayout.LayoutParams(0, Ui.dp(this, 48), 1));

        ImageButton toolbarAction = new ImageButton(this);
        toolbarAction.setColorFilter(Color.WHITE);
        toolbarAction.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        toolbarAction.setBackgroundColor(Color.TRANSPARENT);
        toolbarAction.setPadding(Ui.dp(this, 12), Ui.dp(this, 12), Ui.dp(this, 12), Ui.dp(this, 12));
        toolbarAction.setMinimumWidth(Ui.dp(this, 48));
        toolbarAction.setMinimumHeight(Ui.dp(this, 48));
        toolbar.addView(toolbarAction, new LinearLayout.LayoutParams(Ui.dp(this, 48), Ui.dp(this, 48)));
        homeToolbarAction = toolbarAction;
        updateHomeToolbarAction(tab);
        shell.addView(toolbar, Ui.matchWidthWrap());

        LinearLayout normal = createHomeTabPanel(tab);
        ScrollView globalSearchScroll = new ScrollView(this);
        hideScrollbars(globalSearchScroll);
        globalSearchScroll.setFillViewport(false);
        globalSearchScroll.setClipToPadding(false);
        LinearLayout globalSearchResults = Ui.column(this, 0);
        globalSearchResults.setBackgroundColor(getColor(R.color.canvas));
        globalSearchResults.setPadding(0, 0, 0, 0);
        globalSearchScroll.addView(globalSearchResults, Ui.matchWidthWrap());
        globalSearchScroll.setVisibility(View.GONE);

        FrameLayout body = new FrameLayout(this);
        FrameLayout panelLayer = new FrameLayout(this);
        panelLayer.addView(normal, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        body.addView(panelLayer, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        body.addView(globalSearchScroll, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        shell.addView(body, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        View divider = new View(this);
        divider.setBackgroundColor(getColor(R.color.outline));
        shell.addView(divider, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 4)));
        LinearLayout tabs = Ui.row(this, 0);
        tabs.setBackgroundColor(getColor(R.color.surface));
        tabs.setElevation(Ui.dp(this, 4));
        LinearLayout chatsNav = Ui.bottomNavItem(this, "Đoạn chat", R.drawable.ic_nav_chats, tab == Tab.CHATS);
        LinearLayout friendsNav = Ui.bottomNavItem(this, "Bạn bè", R.drawable.ic_nav_friends, tab == Tab.FRIENDS);
        LinearLayout profileNav = Ui.bottomNavItem(this, "Hồ sơ", R.drawable.ic_nav_profile, tab == Tab.PROFILE);
        homeChatsNav = chatsNav;
        homeFriendsNav = friendsNav;
        homeProfileNav = profileNav;
        tabs.addView(chatsNav, new LinearLayout.LayoutParams(0, Ui.dp(this, 64), 1));
        tabs.addView(friendsNav, new LinearLayout.LayoutParams(0, Ui.dp(this, 64), 1));
        tabs.addView(profileNav, new LinearLayout.LayoutParams(0, Ui.dp(this, 64), 1));
        shell.addView(tabs, Ui.matchWidthWrap());
        homeShell = shell;
        homePanelLayer = panelLayer;
        homePanel = normal;
        homeSearchResults = globalSearchResults;
        root.addView(shell, Ui.match());
        observeGlobalSearchCache();
        finishScreenSwap(swap);
        search.clearFocus();
        root.requestFocus();
        chatsNav.setOnClickListener(view -> showHome(Tab.CHATS, directionForHomeTab(Tab.CHATS)));
        friendsNav.setOnClickListener(view -> showHome(Tab.FRIENDS, directionForHomeTab(Tab.FRIENDS)));
        profileNav.setOnClickListener(view -> showHome(Tab.PROFILE, directionForHomeTab(Tab.PROFILE)));

        search.setOnFocusChangeListener((view, hasFocus) -> {
            animateGlobalSearchAppearance(search, searchIcon, searchBackground,
                    searchIconColor, searchStyleAnimator, hasFocus);
            setGlobalSearchMode(search, panelLayer, globalSearchScroll, globalSearchResults);
            if (hasFocus) Ui.requestSoftKeyboard(this, search);
        });
        search.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence value, int start, int count, int after) { }

            @Override
            public void onTextChanged(CharSequence value, int start, int before, int count) {
                globalUserSearchQuery = value.toString();
                setGlobalSearchMode(search, panelLayer, globalSearchScroll, globalSearchResults);
                scheduleUserSearch(globalUserSearchQuery, globalSearchResults,
                        globalUserSearchQuery.trim().length() < 2 ? 0 : 300);
            }

            @Override
            public void afterTextChanged(Editable value) { }
        });
        search.setOnEditorActionListener((view, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                scheduleUserSearch(globalUserSearchQuery, globalSearchResults, 0);
                return true;
            }
            return false;
        });

        setGlobalSearchMode(search, panelLayer, globalSearchScroll, globalSearchResults);
        if (!globalUserSearchQuery.trim().isEmpty()) {
            scheduleUserSearch(globalUserSearchQuery, globalSearchResults, 0);
        }
    }

    private LinearLayout createHomeTabPanel(Tab tab) {
        LinearLayout normal = Ui.column(this, 0);
        LinearLayout content = Ui.column(this, 12);
        if (tab == Tab.PROFILE) {
            normal.setBackgroundColor(getColor(R.color.canvas));
            content.setBackgroundColor(getColor(R.color.canvas));
            content.setPadding(0, 0, 0, 0);
        } else {
            content.setBackgroundColor(getColor(R.color.canvas));
            content.setPadding(0, 0, 0, 0);
        }

        RadioGroup filters = null;
        RadioButton directFilter = null;
        RadioButton groupFilter = null;
        FrameLayout filterTrackView = null;
        View filterIndicatorView = null;
        if (tab == Tab.CHATS) {
            filters = new RadioGroup(this);
            filters.setOrientation(RadioGroup.HORIZONTAL);
            filters.setContentDescription("Phân loại cuộc trò chuyện");
            filters.setBackgroundColor(Color.TRANSPARENT);
            filters.setPadding(0, 0, 0, 0);
            filters.setBaselineAligned(false);
            directFilter = Ui.chatFilterButton(this, "Chat riêng");
            groupFilter = Ui.chatFilterButton(this, "Chat nhóm");
            directFilter.setId(View.generateViewId());
            groupFilter.setId(View.generateViewId());
            filters.addView(directFilter, new RadioGroup.LayoutParams(0, Ui.dp(this, 52), 1));
            filters.addView(groupFilter, new RadioGroup.LayoutParams(0, Ui.dp(this, 52), 1));
            filterTrackView = new FrameLayout(this);
            filterTrackView.addView(filters, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            filterIndicatorView = new View(this);
            filterIndicatorView.setBackgroundColor(getColor(R.color.chat_accent));
            filterIndicatorView.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            filterTrackView.addView(filterIndicatorView, new FrameLayout.LayoutParams(
                    Ui.dp(this, 4), Ui.dp(this, 4), Gravity.BOTTOM | Gravity.LEFT));
            LinearLayout filterRow = Ui.row(this, 0);
            filterRow.setBackgroundColor(getColor(R.color.surface));
            filterRow.setPadding(0, 0, 0, 0);
            filterRow.addView(filterTrackView, new LinearLayout.LayoutParams(0, Ui.dp(this, 52), 1));
            normal.addView(filterRow, Ui.matchWidthWrap());
            View filterDivider = new View(this);
            filterDivider.setBackgroundColor(getColor(R.color.chat_divider));
            normal.addView(filterDivider, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 4)));
            styleChatFilters(directFilter, groupFilter, chatFilter);
            filters.check(chatFilter == ChatFilter.DIRECT ? directFilter.getId() : groupFilter.getId());
        }

        ScrollView pageScroll = new ScrollView(this);
        hideScrollbars(pageScroll);
        pageScroll.setFillViewport(tab == Tab.PROFILE);
        pageScroll.setClipToPadding(false);
        pageScroll.addView(content, Ui.matchWidthWrap());
        normal.addView(pageScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        if (tab == Tab.CHATS) {
            showChatsPanel(content, filters, directFilter, groupFilter,
                    filterTrackView, filterIndicatorView);
        } else if (tab == Tab.FRIENDS) {
            showFriendsPanel(content);
        } else {
            showProfilePanel(content);
        }
        return normal;
    }

    private boolean hasActiveHomeShell() {
        return currentScreenIdentity != null
                && currentScreenIdentity.startsWith("home:")
                && homeShell != null
                && homeShell.getParent() == root;
    }

    private void switchHomeTab(Tab tab, ScreenDirection direction) {
        boolean sameTab = tab == currentHomeTab;
        resetGlobalSearchForTabSwitch();
        boolean animatePanel = !sameTab && homePanelLayer != null
                && homePanelLayer.getVisibility() == View.VISIBLE;
        currentHomeTab = tab;
        currentScreenIdentity = "home:" + tab.name();
        updateHomeToolbarAction(tab);
        updateHomeNavigationSelection(tab);

        View outgoing = homePanel;
        LinearLayout incoming = createHomeTabPanel(tab);
        homePanel = incoming;
        FrameLayout.LayoutParams panelLayout = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        if (outgoing == null || !animatePanel || direction == ScreenDirection.NONE) {
            cancelHomeTabTransition();
            if (outgoing != null && outgoing.getParent() == homePanelLayer) {
                homePanelLayer.removeView(outgoing);
            }
            homePanelLayer.removeAllViews();
            homePanelLayer.addView(incoming, panelLayout);
            return;
        }

        cancelHomeTabTransition();
        // cancelHomeTabTransition removes only a previous outgoing view; retain the active panel.
        View activeOutgoing = homePanelLayer.getChildCount() == 0
                ? outgoing : homePanelLayer.getChildAt(0);
        if (activeOutgoing != null && activeOutgoing.getParent() == homePanelLayer) {
            activeOutgoing.setTranslationX(0f);
        }
        homePanelLayer.addView(incoming, panelLayout);
        int generation = homeTabTransitionGeneration;
        int width = homePanelLayer.getWidth() > 0
                ? homePanelLayer.getWidth() : getResources().getDisplayMetrics().widthPixels;
        float distance = Math.max(1, width);
        float incomingStart = direction == ScreenDirection.BACK ? -distance : distance;
        float outgoingEnd = -incomingStart;
        incoming.setTranslationX(incomingStart);

        if (activeOutgoing != null) {
            activeOutgoing.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            homeTabOutgoing = activeOutgoing;
        }
        View touchBlocker = new View(this);
        touchBlocker.setBackgroundColor(Color.TRANSPARENT);
        touchBlocker.setClickable(true);
        touchBlocker.setFocusable(false);
        touchBlocker.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        touchBlocker.setOnTouchListener((view, event) -> true);
        homePanelLayer.addView(touchBlocker, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        homeTabTouchBlocker = touchBlocker;

        android.animation.AnimatorSet animator = new android.animation.AnimatorSet();
        if (activeOutgoing != null) {
            animator.playTogether(
                    android.animation.ObjectAnimator.ofFloat(incoming, View.TRANSLATION_X, incomingStart, 0f),
                    android.animation.ObjectAnimator.ofFloat(activeOutgoing, View.TRANSLATION_X, 0f, outgoingEnd));
        } else {
            animator.playTogether(android.animation.ObjectAnimator.ofFloat(
                    incoming, View.TRANSLATION_X, incomingStart, 0f));
        }
        animator.setDuration(SCREEN_TRANSITION_DURATION_MS);
        animator.setInterpolator(new android.view.animation.DecelerateInterpolator(1.4f));
        animator.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(android.animation.Animator animation) {
                if (generation != homeTabTransitionGeneration) return;
                if (activeOutgoing != null && activeOutgoing.getParent() == homePanelLayer) {
                    homePanelLayer.removeView(activeOutgoing);
                }
                if (touchBlocker.getParent() == homePanelLayer) {
                    homePanelLayer.removeView(touchBlocker);
                }
                incoming.setTranslationX(0f);
                if (activeOutgoing != null) {
                    activeOutgoing.setTranslationX(0f);
                    activeOutgoing.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_AUTO);
                }
                homeTabOutgoing = null;
                homeTabTouchBlocker = null;
                homeTabAnimator = null;
            }
        });
        homeTabAnimator = animator;
        animator.start();
    }

    private void resetGlobalSearchForTabSwitch() {
        EditText search = globalSearchField;
        if (search != null && search.hasFocus()) {
            InputMethodManager input = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
            if (input != null) input.hideSoftInputFromWindow(search.getWindowToken(), 0);
            search.clearFocus();
        }
        if (search != null && search.length() > 0) {
            search.setText("");
        }
        globalUserSearchQuery = "";
        userSearchRequestGeneration++;
        if (pendingUserSearch != null) {
            mainHandler.removeCallbacks(pendingUserSearch);
            pendingUserSearch = null;
        }
        if (homeSearchResults != null) {
            homeSearchResults.removeAllViews();
            homeSearchResults.addView(homeListState(
                    "Tìm người dùng theo tên, email hoặc số điện thoại."), Ui.matchWidthWrap());
        }
    }

    private void updateHomeToolbarAction(Tab tab) {
        if (homeToolbarAction == null) return;
        boolean settings = tab == Tab.PROFILE;
        homeToolbarAction.setImageResource(settings ? R.drawable.ic_settings : R.drawable.ic_add);
        homeToolbarAction.setContentDescription(settings ? "Tài khoản và bảo mật" : "Thêm bạn hoặc nhóm");
        homeToolbarAction.setOnClickListener(view -> {
            if (settings) {
                navigateToProfileDestination(ProfileDestination.ACCOUNT_SECURITY);
            } else {
                showAddChoice();
            }
        });
    }

    private void updateHomeNavigationSelection(Tab selectedTab) {
        updateHomeNavigationItem(homeChatsNav, "Đoạn chat", selectedTab == Tab.CHATS);
        updateHomeNavigationItem(homeFriendsNav, "Bạn bè", selectedTab == Tab.FRIENDS);
        updateHomeNavigationItem(homeProfileNav, "Hồ sơ", selectedTab == Tab.PROFILE);
    }

    private void updateHomeNavigationItem(LinearLayout item, String label, boolean selected) {
        if (item == null) return;
        boolean wasSelected = item.isSelected();
        item.setSelected(selected);
        item.setContentDescription(label + (selected ? ", đang chọn" : ""));
        ImageView icon = (ImageView) item.getChildAt(0);
        TextView text = (TextView) item.getChildAt(1);
        int color = getColor(selected ? R.color.chat_accent : R.color.muted_ink);
        icon.setColorFilter(color);
        text.setTextColor(color);
        text.setTypeface(android.graphics.Typeface.create(
                selected ? "sans-serif-medium" : "sans-serif", android.graphics.Typeface.NORMAL));

        item.animate().cancel();
        if (selected && !wasSelected) {
            item.setScaleX(0.96f);
            item.setScaleY(0.96f);
            item.animate().scaleX(1.06f).scaleY(1.06f).setDuration(100)
                    .withEndAction(() -> item.animate().scaleX(1f).scaleY(1f)
                            .setDuration(120).start())
                    .start();
        } else if (!selected) {
            item.animate().scaleX(1f).scaleY(1f).setDuration(160).start();
        }
    }

    private void setGlobalSearchMode(EditText search, View homeContent, View searchContent,
            LinearLayout results) {
        boolean searching = search.hasFocus() || !search.getText().toString().trim().isEmpty();
        homeContent.setVisibility(searching ? View.GONE : View.VISIBLE);
        searchContent.setVisibility(searching ? View.VISIBLE : View.GONE);
        if (!searching) {
            userSearchRequestGeneration++;
            if (pendingUserSearch != null) {
                mainHandler.removeCallbacks(pendingUserSearch);
                pendingUserSearch = null;
            }
        } else if (search.getText().toString().trim().isEmpty() && results.getChildCount() == 0) {
            results.addView(homeListState("Tìm người dùng theo tên, email hoặc số điện thoại."),
                    Ui.matchWidthWrap());
        }
    }

    private void scheduleUserSearch(String query, LinearLayout results, long delayMillis) {
        scheduleUserSearch(query, results, delayMillis, false);
    }

    private void scheduleUserSearch(String query, LinearLayout results, long delayMillis, boolean explicitRetry) {
        if (pendingUserSearch != null) mainHandler.removeCallbacks(pendingUserSearch);
        userSearchRequestGeneration++;
        String requestedQuery = query.trim();
        pendingUserSearch = () -> renderGlobalUserSearch(requestedQuery, results, explicitRetry);
        mainHandler.postDelayed(pendingUserSearch, delayMillis);
    }

    private void renderGlobalUserSearch(String query, LinearLayout results, boolean explicitRetry) {
        int requestGeneration = ++userSearchRequestGeneration;
        results.removeAllViews();
        if (query.isEmpty()) {
            cachedGlobalRemoteSearchQuery = "";
            cachedGlobalRemoteSearchProfiles = List.of();
            cachedGlobalRemoteSearchComplete = false;
            results.addView(homeListState("Tìm đoạn chat và bạn bè đã lưu trên thiết bị."), Ui.matchWidthWrap());
            return;
        }
        renderCachedGlobalSearchResults(query, results);
        if (query.length() < 2) {
            cachedGlobalRemoteSearchQuery = query;
            cachedGlobalRemoteSearchProfiles = List.of();
            cachedGlobalRemoteSearchComplete = false;
            results.addView(homeListState(results.getChildCount() == 0
                    ? "Nhập ít nhất 2 ký tự để tìm tài khoản mới."
                    : "Nhập thêm ký tự để tìm tài khoản mới."), Ui.matchWidthWrap());
            return;
        }
        cachedGlobalRemoteSearchQuery = query;
        cachedGlobalRemoteSearchProfiles = List.of();
        cachedGlobalRemoteSearchComplete = false;
        TextView loading = homeListState("Đang tìm tài khoản mới…");
        results.addView(loading, Ui.matchWidthWrap());
        api.searchUsers(query, new ApiClient.Callback<>() {
            @Override
            public void onSuccess(List<Models.Profile> profiles) {
                if (requestGeneration != userSearchRequestGeneration || profileDestination != null || authScreen != null) return;
                cachedGlobalRemoteSearchQuery = query;
                cachedGlobalRemoteSearchProfiles = profiles == null ? List.of() : List.copyOf(profiles);
                cachedGlobalRemoteSearchComplete = true;
                results.removeAllViews();
                Set<String> currentCachedFriendIds = renderCachedGlobalSearchResults(query, results);
                renderGlobalRemoteSearchResults(cachedGlobalRemoteSearchProfiles,
                        currentCachedFriendIds, results);
            }

            @Override
            public void onFailure(ApiClient.ApiFailure failure) {
                if (requestGeneration != userSearchRequestGeneration || profileDestination != null || authScreen != null) return;
                results.removeView(loading);
                results.addView(homeListState("Tìm tài khoản mới cần kết nối mạng."), Ui.matchWidthWrap());
                Button retry = Ui.secondaryButton(MainActivity.this, "Thử lại tìm kiếm");
                results.addView(retry, Ui.matchWidthWrap());
                retry.setOnClickListener(view -> scheduleUserSearch(query, results, 0, true));
                if (explicitRetry) showFailureToast(failure);
                handleAuthFailure(failure);
            }
        });
    }

    private Set<String> renderCachedGlobalSearchResults(String query, LinearLayout results) {
        String normalized = query.trim().toLowerCase(Locale.ROOT);
        LinearLayout localResults = Ui.column(this, 0);
        Set<String> friendIds = new HashSet<>();
        ArrayList<Models.Conversation> conversations = new ArrayList<>();
        List<Models.Conversation> searchConversations = cachedGlobalSearchConversations != null
                ? cachedGlobalSearchConversations : cachedHomeConversations;
        if (searchConversations != null) {
            for (Models.Conversation conversation : searchConversations) {
                if (conversationRowTitle(conversation).toLowerCase(Locale.ROOT).contains(normalized)) {
                    conversations.add(conversation);
                    for (UUID memberId : conversation.memberUserIds) {
                        if (session == null || !session.userId().equals(memberId)) {
                            friendIds.add(memberId.toString());
                        }
                    }
                }
            }
        }
        ArrayList<Models.Friend> friends = new ArrayList<>();
        List<Models.Friend> searchFriends = cachedGlobalSearchFriends != null
                ? cachedGlobalSearchFriends : cachedHomeFriends;
        if (searchFriends != null) {
            for (Models.Friend friend : searchFriends) {
                if (matchesCachedFriend(friend, normalized)) {
                    friends.add(friend);
                    friendIds.add(friend.userId.toString());
                }
            }
        }
        ArrayList<Models.Friend> incoming = new ArrayList<>();
        List<Models.Friend> searchIncoming = cachedGlobalSearchIncomingFriends != null
                ? cachedGlobalSearchIncomingFriends : cachedHomeIncomingFriends;
        if (searchIncoming != null) {
            for (Models.Friend friend : searchIncoming) {
                if (matchesCachedFriend(friend, normalized)) {
                    incoming.add(friend);
                    friendIds.add(friend.userId.toString());
                }
            }
        }
        if (!conversations.isEmpty()) {
            localResults.addView(Ui.sectionTitle(this, "Đoạn chat đã lưu"), Ui.matchWidthWrap());
            for (Models.Conversation conversation : conversations) {
                localResults.addView(conversationRow(conversation).row, Ui.matchWidthWrap());
            }
        }
        if (!friends.isEmpty()) {
            if (localResults.getChildCount() > 0) addProfileDivider(localResults);
            localResults.addView(Ui.sectionTitle(this, "Bạn bè đã lưu"), Ui.matchWidthWrap());
            for (Models.Friend friend : friends) localResults.addView(friendRow(friend, false), Ui.matchWidthWrap());
        }
        if (!incoming.isEmpty()) {
            if (localResults.getChildCount() > 0) addProfileDivider(localResults);
            localResults.addView(Ui.sectionTitle(this, "Lời mời đã lưu"), Ui.matchWidthWrap());
            for (Models.Friend friend : incoming) localResults.addView(friendRow(friend, true), Ui.matchWidthWrap());
        }
        if (localResults.getChildCount() > 0) {
            localResults.setTag(GLOBAL_SEARCH_CACHE_TAG);
            results.addView(localResults, 0, Ui.matchWidthWrap());
        }
        return friendIds;
    }

    private void renderGlobalRemoteSearchResults(List<Models.Profile> profiles,
            Set<String> cachedFriendIds, LinearLayout results) {
        removeTaggedGlobalSearchResult(results, GLOBAL_SEARCH_REMOTE_TAG);
        LinearLayout remoteResults = Ui.column(this, 0);
        remoteResults.setTag(GLOBAL_SEARCH_REMOTE_TAG);
        ArrayList<Models.Profile> remoteProfiles = new ArrayList<>();
        for (Models.Profile candidate : profiles) {
            if (session != null && candidate.id.equals(session.userId())) continue;
            if (cachedFriendIds.contains(candidate.id.toString())) continue;
            remoteProfiles.add(candidate);
        }
        if (!remoteProfiles.isEmpty()) {
            if (results.getChildCount() > 0) addProfileDivider(remoteResults);
            remoteResults.addView(Ui.sectionTitle(this, "Tài khoản mới"), Ui.matchWidthWrap());
            for (Models.Profile candidate : remoteProfiles) {
                remoteResults.addView(profileSearchRow(candidate), Ui.matchWidthWrap());
            }
        } else {
            remoteResults.addView(homeListState("Không tìm thấy tài khoản mới."), Ui.matchWidthWrap());
        }
        results.addView(remoteResults, Ui.matchWidthWrap());
    }

    private void removeTaggedGlobalSearchResult(LinearLayout results, String tag) {
        for (int index = results.getChildCount() - 1; index >= 0; index--) {
            View child = results.getChildAt(index);
            if (tag.equals(child.getTag())) results.removeViewAt(index);
        }
    }

    private void refreshVisibleGlobalSearchCacheResults() {
        if (globalSearchField == null || homeSearchResults == null
                || globalUserSearchQuery.trim().isEmpty()
                || profileDestination != null || authScreen != null) return;
        String query = globalUserSearchQuery.trim();
        removeTaggedGlobalSearchResult(homeSearchResults, GLOBAL_SEARCH_CACHE_TAG);
        Set<String> cachedFriendIds = renderCachedGlobalSearchResults(query, homeSearchResults);
        removeTaggedGlobalSearchResult(homeSearchResults, GLOBAL_SEARCH_REMOTE_TAG);
        if (cachedGlobalRemoteSearchComplete && query.equals(cachedGlobalRemoteSearchQuery)) {
            renderGlobalRemoteSearchResults(cachedGlobalRemoteSearchProfiles,
                    cachedFriendIds, homeSearchResults);
        }
    }

    private void observeGlobalSearchCache() {
        String accountId = currentAccountId();
        if (accountId == null || chatRepository == null || globalSearchConversationsSource != null) return;
        globalSearchConversationsSource = chatRepository.observeConversations(accountId);
        globalSearchConversationsObserver = rows -> {
            if (!accountId.equals(currentAccountId())) return;
            cachedGlobalSearchConversations = rows == null ? List.of() : List.copyOf(rows);
            refreshVisibleGlobalSearchCacheResults();
        };
        globalSearchConversationsSource.observeForever(globalSearchConversationsObserver);

        globalSearchFriendsSource = chatRepository.observeFriends(accountId);
        globalSearchFriendsObserver = rows -> {
            if (!accountId.equals(currentAccountId())) return;
            cachedGlobalSearchFriends = rows == null ? List.of() : List.copyOf(rows);
            refreshVisibleGlobalSearchCacheResults();
        };
        globalSearchFriendsSource.observeForever(globalSearchFriendsObserver);

        globalSearchIncomingFriendsSource = chatRepository.observeIncomingFriendRequests(accountId);
        globalSearchIncomingFriendsObserver = rows -> {
            if (!accountId.equals(currentAccountId())) return;
            cachedGlobalSearchIncomingFriends = rows == null ? List.of() : List.copyOf(rows);
            refreshVisibleGlobalSearchCacheResults();
        };
        globalSearchIncomingFriendsSource.observeForever(globalSearchIncomingFriendsObserver);
    }

    private void removeGlobalSearchCacheObservers() {
        if (globalSearchConversationsSource != null && globalSearchConversationsObserver != null) {
            globalSearchConversationsSource.removeObserver(globalSearchConversationsObserver);
        }
        if (globalSearchFriendsSource != null && globalSearchFriendsObserver != null) {
            globalSearchFriendsSource.removeObserver(globalSearchFriendsObserver);
        }
        if (globalSearchIncomingFriendsSource != null && globalSearchIncomingFriendsObserver != null) {
            globalSearchIncomingFriendsSource.removeObserver(globalSearchIncomingFriendsObserver);
        }
        globalSearchConversationsSource = null;
        globalSearchConversationsObserver = null;
        globalSearchFriendsSource = null;
        globalSearchFriendsObserver = null;
        globalSearchIncomingFriendsSource = null;
        globalSearchIncomingFriendsObserver = null;
        cachedGlobalSearchConversations = null;
        cachedGlobalSearchFriends = null;
        cachedGlobalSearchIncomingFriends = null;
        cachedGlobalRemoteSearchQuery = "";
        cachedGlobalRemoteSearchProfiles = List.of();
        cachedGlobalRemoteSearchComplete = false;
    }

    private boolean matchesCachedFriend(Models.Friend friend, String normalizedQuery) {
        return friend.displayName.toLowerCase(Locale.ROOT).contains(normalizedQuery)
                || friend.handle.toLowerCase(Locale.ROOT).contains(normalizedQuery);
    }

    private void animateGlobalSearchAppearance(EditText search,
            android.graphics.drawable.Drawable searchIcon,
            android.graphics.drawable.TransitionDrawable searchBackground,
            int[] searchIconColor,
            android.animation.ValueAnimator[] activeAnimator,
            boolean focused) {
        if (activeAnimator[0] != null) {
            activeAnimator[0].cancel();
        }

        int startText = search.getCurrentTextColor();
        int targetText = getColor(focused ? R.color.ink : R.color.on_primary);
        int startHint = search.getHintTextColors().getDefaultColor();
        int targetHint = getColor(focused ? R.color.chat_search_hint : R.color.chat_toolbar_hint);
        int startIcon = searchIconColor[0];
        int targetIcon = focused ? getColor(R.color.chat_search_hint) : Color.WHITE;
        int startLeft = search.getPaddingLeft();
        int startTop = search.getPaddingTop();
        int startRight = search.getPaddingRight();
        int startBottom = search.getPaddingBottom();
        int targetHorizontalPadding = focused ? Ui.dp(this, 16) : 0;
        int targetVerticalPadding = focused ? Ui.dp(this, 8) : 0;

        if (focused) {
            searchBackground.startTransition(180);
        } else {
            searchBackground.reverseTransition(180);
        }

        android.animation.ValueAnimator animator = android.animation.ValueAnimator.ofFloat(0f, 1f);
        activeAnimator[0] = animator;
        animator.setDuration(180);
        animator.addUpdateListener(animation -> {
            float fraction = (float) animation.getAnimatedValue();
            search.setTextColor(Ui.blendColors(startText, targetText, fraction));
            search.setHintTextColor(Ui.blendColors(startHint, targetHint, fraction));
            int iconColor = Ui.blendColors(startIcon, targetIcon, fraction);
            searchIcon.setTint(iconColor);
            searchIconColor[0] = iconColor;
            search.setPadding(
                    Math.round(startLeft + (targetHorizontalPadding - startLeft) * fraction),
                    Math.round(startTop + (targetVerticalPadding - startTop) * fraction),
                    Math.round(startRight + (targetHorizontalPadding - startRight) * fraction),
                    Math.round(startBottom + (targetVerticalPadding - startBottom) * fraction));
        });
        animator.start();
    }

    private void showChatsPanel(LinearLayout content, RadioGroup filters,
            RadioButton directFilter, RadioButton groupFilter,
            FrameLayout filterTrackView, View filterIndicatorView) {
        removeHomeDataObservers();
        chatFilterIndicatorTrack = filterTrackView;
        chatFilterIndicator = filterIndicatorView;
        filterTrackView.addOnLayoutChangeListener((view, left, top, right, bottom,
                oldLeft, oldTop, oldRight, oldBottom) -> {
            if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop) {
                filterTrackView.post(() -> {
                    if (chatFilterIndicatorTrack == filterTrackView) {
                        positionChatFilterIndicator(directFilter, groupFilter);
                    }
                });
            }
        });
        filterTrackView.post(() -> {
            if (chatFilterIndicatorTrack == filterTrackView) {
                positionChatFilterIndicator(directFilter, groupFilter);
            }
        });
        TextView result = homeListState("Đang tải cuộc trò chuyện…");
        content.addView(result, Ui.matchWidthWrap());
        LinearLayout conversationList = Ui.column(this, 0);
        conversationList.setBackgroundColor(getColor(R.color.surface));
        content.addView(conversationList, Ui.matchWidthWrap());
        homeConversationResult = result;
        homeConversationList = conversationList;
        cachedHomeConversations = null;
        @SuppressWarnings("unchecked")
        List<Models.Conversation>[] loadedConversations = new List[] {null};

        filters.setOnCheckedChangeListener((group, checkedId) -> {
            ChatFilter nextFilter = checkedId == directFilter.getId()
                    ? ChatFilter.DIRECT : ChatFilter.GROUP;
            boolean filterChanged = chatFilter != nextFilter;
            chatFilter = nextFilter;
            styleChatFilters(directFilter, groupFilter, chatFilter);
            if (filterChanged) {
                animateChatFilterIndicator(nextFilter, directFilter, groupFilter);
            }
            if (loadedConversations[0] != null) {
                if (filterChanged) {
                    animateChatFilterTransition(conversationList, result, loadedConversations, nextFilter);
                } else {
                    renderHomeConversations(conversationList, result, loadedConversations[0], "");
                }
            }
        });
        String accountId = currentAccountId();
        if (accountId == null) return;
        homeConversationsSource = chatRepository.observeConversations(accountId);
        homeConversationsObserver = conversations -> {
            cachedHomeConversations = conversations == null ? List.of() : List.copyOf(conversations);
            loadedConversations[0] = cachedHomeConversations;
            if (chatFilterTransitionAnimator == null) {
                renderHomeConversations(conversationList, result, cachedHomeConversations, "");
            }
        };
        homeConversationsSource.observeForever(homeConversationsObserver);
    }

    private void positionChatFilterIndicator(RadioButton directFilter, RadioButton groupFilter) {
        View indicator = chatFilterIndicator;
        if (indicator == null || directFilter.getWidth() <= 0 || groupFilter.getWidth() <= 0) return;
        stopChatFilterIndicatorAnimator();
        RadioButton selected = chatFilter == ChatFilter.DIRECT ? directFilter : groupFilter;
        ViewGroup.LayoutParams rawParams = indicator.getLayoutParams();
        if (rawParams instanceof FrameLayout.LayoutParams) {
            FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) rawParams;
            params.width = selected.getWidth();
            indicator.setLayoutParams(params);
        }
        indicator.setTranslationX(selected.getLeft());
    }

    private void animateChatFilterIndicator(ChatFilter targetFilter,
            RadioButton directFilter, RadioButton groupFilter) {
        View indicator = chatFilterIndicator;
        if (indicator == null) return;
        RadioButton target = targetFilter == ChatFilter.DIRECT ? directFilter : groupFilter;
        if (target.getWidth() <= 0) {
            FrameLayout track = chatFilterIndicatorTrack;
            if (track != null) {
                track.post(() -> {
                    if (chatFilter == targetFilter && indicator == chatFilterIndicator) {
                        animateChatFilterIndicator(targetFilter, directFilter, groupFilter);
                    }
                });
            }
            return;
        }

        stopChatFilterIndicatorAnimator();
        ViewGroup.LayoutParams rawParams = indicator.getLayoutParams();
        if (rawParams instanceof FrameLayout.LayoutParams) {
            FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) rawParams;
            if (params.width != target.getWidth()) {
                params.width = target.getWidth();
                indicator.setLayoutParams(params);
            }
        }

        int generation = chatFilterIndicatorGeneration;
        float targetX = target.getLeft();
        android.animation.ValueAnimator animator = android.animation.ValueAnimator.ofFloat(
                indicator.getTranslationX(), targetX);
        animator.setDuration(SCREEN_TRANSITION_DURATION_MS);
        animator.setInterpolator(new android.view.animation.DecelerateInterpolator(1.4f));
        animator.addUpdateListener(valueAnimator -> {
            if (generation == chatFilterIndicatorGeneration && indicator == chatFilterIndicator) {
                indicator.setTranslationX((float) valueAnimator.getAnimatedValue());
            }
        });
        animator.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(android.animation.Animator animation) {
                if (generation != chatFilterIndicatorGeneration || indicator != chatFilterIndicator) return;
                indicator.setTranslationX(target.getLeft());
                chatFilterIndicatorAnimator = null;
            }
        });
        chatFilterIndicatorAnimator = animator;
        animator.start();
    }

    private void stopChatFilterIndicatorAnimator() {
        chatFilterIndicatorGeneration++;
        if (chatFilterIndicatorAnimator != null) {
            android.animation.ValueAnimator animator = chatFilterIndicatorAnimator;
            chatFilterIndicatorAnimator = null;
            animator.removeAllUpdateListeners();
            animator.removeAllListeners();
            animator.cancel();
        }
    }

    private void cancelChatFilterIndicatorAnimation() {
        stopChatFilterIndicatorAnimator();
        chatFilterIndicator = null;
        chatFilterIndicatorTrack = null;
    }

    private void animateChatFilterTransition(LinearLayout conversationList, TextView result,
            List<Models.Conversation>[] loadedConversations, ChatFilter targetFilter) {
        cancelChatFilterTransition();
        int width = conversationList.getWidth();
        if (width <= 0) {
            renderHomeConversations(conversationList, result, loadedConversations[0], "");
            return;
        }

        int generation = chatFilterTransitionGeneration;
        float incomingDirection = targetFilter == ChatFilter.GROUP ? 1f : -1f;
        float incomingStart = incomingDirection * width;
        float outgoingEnd = -incomingStart;

        android.animation.AnimatorSet outgoing = new android.animation.AnimatorSet();
        outgoing.playTogether(
                android.animation.ObjectAnimator.ofFloat(conversationList,
                        View.TRANSLATION_X, 0f, outgoingEnd),
                android.animation.ObjectAnimator.ofFloat(conversationList,
                        View.ALPHA, 1f, 0f),
                android.animation.ObjectAnimator.ofFloat(result,
                        View.TRANSLATION_X, 0f, outgoingEnd),
                android.animation.ObjectAnimator.ofFloat(result,
                        View.ALPHA, 1f, 0f));
        outgoing.setDuration(SCREEN_TRANSITION_DURATION_MS / 2);
        outgoing.setInterpolator(new android.view.animation.DecelerateInterpolator(1.4f));
        outgoing.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(android.animation.Animator animation) {
                if (generation != chatFilterTransitionGeneration
                        || conversationList != homeConversationList
                        || result != homeConversationResult) return;

                conversationList.setTranslationX(incomingStart);
                conversationList.setAlpha(0f);
                result.setTranslationX(incomingStart);
                result.setAlpha(0f);
                renderHomeConversations(conversationList, result,
                        loadedConversations[0] == null ? List.of() : loadedConversations[0], "");

                android.animation.AnimatorSet incoming = new android.animation.AnimatorSet();
                incoming.playTogether(
                        android.animation.ObjectAnimator.ofFloat(conversationList,
                                View.TRANSLATION_X, incomingStart, 0f),
                        android.animation.ObjectAnimator.ofFloat(conversationList,
                                View.ALPHA, 0f, 1f),
                        android.animation.ObjectAnimator.ofFloat(result,
                                View.TRANSLATION_X, incomingStart, 0f),
                        android.animation.ObjectAnimator.ofFloat(result,
                                View.ALPHA, 0f, 1f));
                incoming.setDuration(SCREEN_TRANSITION_DURATION_MS - SCREEN_TRANSITION_DURATION_MS / 2);
                incoming.setInterpolator(new android.view.animation.DecelerateInterpolator(1.4f));
                incoming.addListener(new android.animation.AnimatorListenerAdapter() {
                    @Override
                    public void onAnimationEnd(android.animation.Animator animation) {
                        if (generation != chatFilterTransitionGeneration) return;
                        resetChatFilterTransitionView(conversationList);
                        resetChatFilterTransitionView(result);
                        chatFilterTransitionAnimator = null;
                    }
                });
                chatFilterTransitionAnimator = incoming;
                incoming.start();
            }
        });
        chatFilterTransitionAnimator = outgoing;
        outgoing.start();
    }

    private void cancelChatFilterTransition() {
        chatFilterTransitionGeneration++;
        if (chatFilterTransitionAnimator != null) {
            chatFilterTransitionAnimator.removeAllListeners();
            chatFilterTransitionAnimator.cancel();
            chatFilterTransitionAnimator = null;
        }
        resetChatFilterTransitionView(homeConversationList);
        resetChatFilterTransitionView(homeConversationResult);
    }

    private void resetChatFilterTransitionView(View view) {
        if (view == null) return;
        view.setTranslationX(0f);
        view.setAlpha(1f);
    }

    private void renderHomeConversations(LinearLayout list, TextView result,
            List<Models.Conversation> conversations, String query) {
        if (conversations.isEmpty() && !homeSyncAttemptFinished) {
            result.setText("Đang tải cuộc trò chuyện đã lưu…");
            result.setVisibility(View.VISIBLE);
            list.removeAllViews();
            return;
        }
        if (conversations.isEmpty() && homeSyncLastFailed) {
            list.removeAllViews();
            result.setText("Chưa có đoạn chat nào được lưu trên thiết bị.");
            result.setVisibility(View.VISIBLE);
            return;
        }
        renderConversationList(list, result, conversations, query);
    }

    private void renderConversationList(LinearLayout list, TextView result,
            List<Models.Conversation> conversations, String query) {
        list.removeAllViews();
        for (HomeConversationRowBinding binding : homeConversationRows.values()) {
            android.view.ViewParent parent = binding.row.getParent();
            if (parent instanceof ViewGroup) {
                ((ViewGroup) parent).removeView(binding.row);
            }
        }
        String normalizedQuery = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        List<Models.Conversation> visible = new ArrayList<>();
        Set<String> presentIds = new HashSet<>();
        for (Models.Conversation conversation : conversations) {
            presentIds.add(conversation.id.toString());
            boolean isGroup = "GROUP".equals(conversation.type);
            if ((chatFilter == ChatFilter.GROUP) != isGroup) {
                continue;
            }
            if (!normalizedQuery.isEmpty()
                    && !conversation.displayName().toLowerCase(Locale.ROOT).contains(normalizedQuery)) {
                continue;
            }
            visible.add(conversation);
        }
        for (String conversationId : new ArrayList<>(homeConversationRows.keySet())) {
            if (!presentIds.contains(conversationId)) homeConversationRows.remove(conversationId);
        }

        if (visible.isEmpty()) {
            String message;
            if (conversations.isEmpty()) {
                message = "Chưa có đoạn chat. Hãy kết bạn hoặc tạo cuộc trò chuyện mới.";
            } else if (!normalizedQuery.isEmpty()) {
                message = "Không tìm thấy đoạn chat phù hợp.";
            } else if (chatFilter == ChatFilter.GROUP) {
                message = "Chưa có chat nhóm.";
            } else {
                message = "Chưa có chat riêng.";
            }
            result.setText(message);
            result.setVisibility(View.VISIBLE);
            return;
        }

        result.setVisibility(View.GONE);
        for (int index = 0; index < visible.size(); index++) {
            if (index > 0) addProfileDivider(list);
            list.addView(conversationRow(visible.get(index)).row, Ui.matchWidthWrap());
        }
    }

    private void styleChatFilters(RadioButton direct, RadioButton group, ChatFilter selected) {
        boolean directSelected = selected == ChatFilter.DIRECT;
        direct.setChecked(directSelected);
        group.setChecked(!directSelected);
        direct.setBackgroundColor(Color.TRANSPARENT);
        group.setBackgroundColor(Color.TRANSPARENT);
        direct.setTextColor(getColor(directSelected ? R.color.chat_accent : R.color.muted_ink));
        group.setTextColor(getColor(directSelected ? R.color.muted_ink : R.color.chat_accent));
        direct.setTypeface(android.graphics.Typeface.create(
                "sans-serif", android.graphics.Typeface.NORMAL));
        group.setTypeface(android.graphics.Typeface.create(
                "sans-serif", android.graphics.Typeface.NORMAL));
    }

    private HomeConversationRowBinding conversationRow(Models.Conversation conversation) {
        String conversationId = conversation.id.toString();
        HomeConversationRowBinding binding = homeConversationRows.get(conversationId);
        if (binding == null) {
            binding = createConversationRow();
            homeConversationRows.put(conversationId, binding);
        }
        bindConversationRow(binding, conversation);
        return binding;
    }

    private HomeConversationRowBinding createConversationRow() {
        LinearLayout row = Ui.row(this, 0);
        applyHomeRowInteraction(row);
        row.setPadding(Ui.dp(this, 20), Ui.dp(this, 12), Ui.dp(this, 16), Ui.dp(this, 12));
        row.setMinimumHeight(Ui.dp(this, 84));

        TextView marker = homeListAvatar("");
        LinearLayout.LayoutParams avatarParams = new LinearLayout.LayoutParams(
                Ui.dp(this, 52), Ui.dp(this, 52));
        avatarParams.rightMargin = Ui.dp(this, 16);
        row.addView(marker, avatarParams);

        LinearLayout description = Ui.column(this, 2);
        TextView title = Ui.titleSmall(this, "");
        title.setMaxLines(1);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        TextView detail = Ui.muted(this, "");
        detail.setMaxLines(1);
        detail.setEllipsize(android.text.TextUtils.TruncateAt.END);
        description.addView(title, Ui.matchWidthWrap());
        description.addView(detail, Ui.matchWidthWrap());
        row.addView(description, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        return new HomeConversationRowBinding(row, marker, title, detail);
    }

    private void bindConversationRow(HomeConversationRowBinding binding, Models.Conversation conversation) {
        String conversationName = conversationRowTitle(conversation);
        binding.marker.setText(homeListInitials(conversationName));
        binding.title.setText(conversationName);
        binding.row.setOnClickListener(view -> showConversation(conversation));

        Models.WireMessage latest = conversation.latestMessage;
        if (latest == null) {
            if (conversation.latestSequence <= 0) {
                binding.previewSequence = 0;
                binding.previewMessageKey = null;
                binding.resolvedPreviewMessageKey = null;
                binding.previewRequestPending = false;
                binding.previewGeneration++;
                setConversationPreview(binding, conversationName, "Chưa có tin nhắn");
            } else if (binding.previewSequence != conversation.latestSequence) {
                binding.previewSequence = conversation.latestSequence;
                binding.previewMessageKey = null;
                binding.resolvedPreviewMessageKey = null;
                binding.previewRequestPending = false;
                binding.previewGeneration++;
                setConversationPreview(binding, conversationName, "Đang tải tin nhắn gần nhất…");
            }
            return;
        }

        String messageKey = latest.id + ":" + latest.clientMessageId + ":" + latest.sequenceNumber;
        if (messageKey.equals(binding.previewMessageKey)) {
            if (messageKey.equals(binding.resolvedPreviewMessageKey) || binding.previewRequestPending) return;
        } else {
            binding.previewMessageKey = messageKey;
            binding.resolvedPreviewMessageKey = null;
            binding.previewSequence = latest.sequenceNumber;
            binding.previewRequestPending = false;
            binding.previewGeneration++;
            setConversationPreview(binding, conversationName, "Đang tải tin nhắn gần nhất…");
        }

        binding.previewRequestPending = true;
        bindLatestMessagePreview(conversation, binding, latest,
                messageKey, binding.previewGeneration);
    }

    private void setConversationPreview(
            HomeConversationRowBinding binding, String conversationName, String summary) {
        binding.preview.setText(summary);
        updateConversationRowDescription(binding.row, conversationName, summary);
    }

    private String conversationRowTitle(Models.Conversation conversation) {
        if ("GROUP".equals(conversation.type)) return conversation.displayName();
        if (session != null) {
            for (UUID memberId : conversation.memberUserIds) {
                if (session.userId().equals(memberId)) continue;
                String name = conversation.memberDisplayNames.get(memberId);
                if (name != null && !name.isBlank()) return name;
            }
        }
        return conversation.displayName();
    }

    private void bindLatestMessagePreview(Models.Conversation conversation,
            HomeConversationRowBinding binding, Models.WireMessage latest,
            String messageKey, long previewGeneration) {
        if (latest.protocolVersion >= 2) {
            conversationKeys.keyForVersion(conversation.id, latest.membershipVersion, identity,
                    new ConversationKeyManager.Callback() {
                        @Override
                        public void onSuccess(byte[] conversationKey) {
                            cryptoIo.execute(() -> decryptAndShowLatestMessage(
                                    conversation, binding, latest,
                                    messageKey, previewGeneration, conversationKey));
                        }

                        @Override
                        public void onFailure(ApiClient.ApiFailure failure) {
                            showUnavailableConversationPreview(
                                    conversation, binding, messageKey, previewGeneration);
                        }
                    });
            return;
        }
        cryptoIo.execute(() -> decryptAndShowLatestMessage(
                conversation, binding, latest, messageKey, previewGeneration, null));
    }

    private void decryptAndShowLatestMessage(Models.Conversation conversation,
            HomeConversationRowBinding binding, Models.WireMessage latest, String messageKey,
            long previewGeneration, byte[] conversationKey) {
        String summary;
        try {
            String plaintext;
            if (latest.protocolVersion >= 2) {
                if (conversationKey == null) throw new IllegalStateException("Conversation key is unavailable.");
                plaintext = MessageCrypto.decryptConversationPayload(
                        conversationKey, conversation.id, latest.senderDeviceId, latest.clientMessageId,
                        latest.membershipVersion, latest.packetKind, latest.nonce, latest.ciphertext);
            } else {
                plaintext = MessageCrypto.decryptText(
                        identities, identity, conversation.id, latest.senderDeviceId, latest.clientMessageId,
                        latest.membershipVersion, latest.packetKind, latest.nonce, latest.ciphertext,
                        latest.ownEnvelope);
            }
            summary = latestMessagePreviewText(latest, plaintext)
                    .replace('\n', ' ').replace('\r', ' ').trim();
            if (summary.isEmpty()) summary = "Tin nhắn trống";
            if ("GROUP".equals(conversation.type)) {
                String senderName = null;
                if (session != null && session.userId().equals(latest.senderUserId)) {
                    senderName = "Bạn";
                } else if (latest.senderUserId != null) {
                    senderName = conversation.memberDisplayNames.get(latest.senderUserId);
                }
                if (senderName == null || senderName.isBlank()) senderName = "Thành viên";
                summary = senderName + ": " + summary;
            } else if (session != null && session.userId().equals(latest.senderUserId)) {
                summary = "Bạn: " + summary;
            }
        } catch (Exception exception) {
            summary = "Tin nhắn chưa thể hiển thị";
        } finally {
            if (conversationKey != null) java.util.Arrays.fill(conversationKey, (byte) 0);
        }
        String finalSummary = summary;
        runOnUiThread(() -> {
            HomeConversationRowBinding current = homeConversationRows.get(conversation.id.toString());
            if (current != binding || binding.previewGeneration != previewGeneration
                    || !messageKey.equals(binding.previewMessageKey)) return;
            binding.previewRequestPending = false;
            binding.resolvedPreviewMessageKey = messageKey;
            String currentName = binding.title.getText().toString();
            setConversationPreview(binding, currentName, finalSummary);
        });
    }

    private void showUnavailableConversationPreview(Models.Conversation conversation,
            HomeConversationRowBinding binding, String messageKey, long previewGeneration) {
        runOnUiThread(() -> {
            HomeConversationRowBinding current = homeConversationRows.get(conversation.id.toString());
            if (current != binding || binding.previewGeneration != previewGeneration
                    || !messageKey.equals(binding.previewMessageKey)) return;
            binding.previewRequestPending = false;
            binding.resolvedPreviewMessageKey = messageKey;
            String message = "Tin nhắn chưa thể hiển thị";
            String currentName = binding.title.getText().toString();
            setConversationPreview(binding, currentName, message);
        });
    }

    private void updateConversationRowDescription(View row, String conversationName, String preview) {
        row.setContentDescription("Mở cuộc trò chuyện " + conversationName + ". " + preview);
    }

    private String latestMessagePreviewText(Models.WireMessage message, String plaintext) {
        if (!"ATTACHMENT".equals(message.packetKind)) return plaintext;
        AttachmentMeta meta = attachmentMeta(plaintext, message.attachmentIds);
        return meta == null ? "Đã gửi tệp" : "Đã gửi " + meta.name;
    }

    private void showFriendsPanel(LinearLayout content) {
        removeHomeDataObservers();
        content.addView(profileSectionHeading("Lời mời kết bạn"), Ui.matchWidthWrap());
        LinearLayout incoming = Ui.column(this, 0);
        incoming.setBackgroundColor(getColor(R.color.surface));
        content.addView(incoming, Ui.matchWidthWrap());
        content.addView(profileSectionHeading("Danh sách bạn bè"), Ui.matchWidthWrap());
        LinearLayout contacts = Ui.column(this, 0);
        contacts.setBackgroundColor(getColor(R.color.surface));
        content.addView(contacts, Ui.matchWidthWrap());
        loadFriendLists(incoming, contacts);
    }

    private View profileSearchRow(Models.Profile profile) {
        LinearLayout row = Ui.row(this, 0);
        row.setBackgroundColor(getColor(R.color.surface));
        row.setPadding(Ui.dp(this, 20), Ui.dp(this, 12), Ui.dp(this, 16), Ui.dp(this, 12));
        row.setMinimumHeight(Ui.dp(this, 84));

        TextView avatar = homeListAvatar(profile.displayName);
        LinearLayout.LayoutParams avatarParams = new LinearLayout.LayoutParams(
                Ui.dp(this, 52), Ui.dp(this, 52));
        avatarParams.rightMargin = Ui.dp(this, 16);
        row.addView(avatar, avatarParams);

        LinearLayout detail = Ui.column(this, 2);
        TextView name = Ui.titleSmall(this, profile.displayName);
        name.setMaxLines(1);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        TextView handle = Ui.muted(this, "@" + profile.handle);
        handle.setMaxLines(1);
        handle.setEllipsize(android.text.TextUtils.TruncateAt.END);
        detail.addView(name, Ui.matchWidthWrap());
        detail.addView(handle, Ui.matchWidthWrap());
        Button add = Ui.compactButton(this, "Kết bạn");
        row.addView(detail, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        LinearLayout.LayoutParams addParams = Ui.wrap();
        addParams.leftMargin = Ui.dp(this, 12);
        row.addView(add, addParams);
        add.setOnClickListener(view -> {
            add.setEnabled(false);
            api.friendAction(profile.id, "request", new ApiClient.Callback<>() {
                @Override
                public void onSuccess(Void ignored) {
                    showToast("Đã gửi lời mời kết bạn.");
                    refreshFriendshipCache();
                    ViewGroup parent = (ViewGroup) row.getParent();
                    if (parent != null) {
                        parent.removeView(row);
                    }
                }

                @Override
                public void onFailure(ApiClient.ApiFailure failure) {
                    add.setEnabled(true);
                    showFailureToast(failure);
                    handleAuthFailure(failure);
                }
            });
        });
        return row;
    }

    private void loadFriendLists(LinearLayout incoming, LinearLayout contacts) {
        incoming.addView(homeListState("Đang tải…"), Ui.matchWidthWrap());
        contacts.addView(homeListState("Đang tải…"), Ui.matchWidthWrap());
        homeIncomingFriendList = incoming;
        homeFriendList = contacts;
        cachedHomeFriends = null;
        cachedHomeIncomingFriends = null;
        String accountId = currentAccountId();
        if (accountId == null) return;
        homeIncomingFriendsSource = chatRepository.observeIncomingFriendRequests(accountId);
        homeIncomingFriendsObserver = friends -> {
            cachedHomeIncomingFriends = friends == null ? List.of() : List.copyOf(friends);
            renderHomeFriendList(incoming, cachedHomeIncomingFriends, true);
        };
        homeIncomingFriendsSource.observeForever(homeIncomingFriendsObserver);

        homeFriendsSource = chatRepository.observeFriends(accountId);
        homeFriendsObserver = friends -> {
            cachedHomeFriends = friends == null ? List.of() : List.copyOf(friends);
            renderHomeFriendList(contacts, cachedHomeFriends, false);
        };
        homeFriendsSource.observeForever(homeFriendsObserver);
    }

    private void renderHomeFriendList(LinearLayout target, List<Models.Friend> friends, boolean incoming) {
        if (target == null) return;
        target.removeAllViews();
        if (friends.isEmpty()) {
            if (!homeSyncAttemptFinished) {
                target.addView(homeListState("Đang tải dữ liệu đã lưu…"), Ui.matchWidthWrap());
                return;
            }
            if (homeSyncLastFailed) {
                target.addView(homeListState(incoming
                        ? "Chưa có lời mời nào được lưu trên thiết bị."
                        : "Chưa có bạn bè nào được lưu trên thiết bị."), Ui.matchWidthWrap());
                return;
            }
            target.addView(homeListState(incoming
                    ? "Không có lời mời mới."
                    : "Chưa có bạn bè được chấp nhận."), Ui.matchWidthWrap());
            return;
        }
        for (int index = 0; index < friends.size(); index++) {
            if (index > 0) addProfileDivider(target);
            target.addView(friendRow(friends.get(index), incoming), Ui.matchWidthWrap());
        }
    }

    private String currentAccountId() {
        return session == null ? null : session.userId().toString();
    }

    private void refreshConversationCache() {
        String accountId = currentAccountId();
        if (accountId != null) chatRepository.syncConversations(accountId, null);
    }

    private void refreshFriendshipCache() {
        String accountId = currentAccountId();
        if (accountId != null) chatRepository.syncFriendships(accountId, null);
    }

    private void refreshProfileCache() {
        String accountId = currentAccountId();
        if (accountId != null) chatRepository.syncProfile(accountId, null);
    }

    private void saveProfileSnapshot(String accountId, long generation, Models.Profile snapshot) {
        if (accountId != null && snapshot != null) {
            chatRepository.saveOwnProfile(accountId, snapshot, generation, null);
        }
    }

    private void syncCurrentAccount() {
        String accountId = currentAccountId();
        if (accountId == null || chatRepository == null) return;
        chatRepository.scheduleOutboxRecovery(accountId);
        if (!accountId.equals(homeSyncAccountId)) {
            homeSyncAccountId = accountId;
            homeSyncAttemptFinished = false;
            homeSyncLastFailed = false;
        }
        if (!networkAvailable) {
            homeSyncAttemptFinished = true;
            homeSyncLastFailed = true;
            refreshVisibleHomeData();
            return;
        }
        chatRepository.flushOutbox(accountId, null);
        chatRepository.syncAccount(accountId, new ChatRepository.Callback<>() {
            @Override
            public void onSuccess(Void ignored) {
                finishHomeSyncAttempt(accountId, null);
            }

            @Override
            public void onFailure(Exception failure) {
                finishHomeSyncAttempt(accountId, failure);
            }
        });
    }

    private void finishHomeSyncAttempt(String accountId, Exception failure) {
        if (isFinishing() || isDestroyed() || !accountId.equals(currentAccountId())) return;
        if (failure instanceof ApiClient.ApiFailure apiFailure) handleAuthFailure(apiFailure);
        if (!accountId.equals(currentAccountId())) return;
        homeSyncAttemptFinished = true;
        homeSyncLastFailed = failure != null;
        refreshVisibleHomeData();
    }

    private void refreshVisibleHomeData() {
        if (chatFilterTransitionAnimator == null && homeConversationList != null
                && homeConversationResult != null && cachedHomeConversations != null) {
            renderHomeConversations(homeConversationList, homeConversationResult, cachedHomeConversations, "");
        }
        if (homeIncomingFriendList != null && cachedHomeIncomingFriends != null) {
            renderHomeFriendList(homeIncomingFriendList, cachedHomeIncomingFriends, true);
        }
        if (homeFriendList != null && cachedHomeFriends != null) {
            renderHomeFriendList(homeFriendList, cachedHomeFriends, false);
        }
        if (homeProfileContent != null && cachedHomeProfile == null && homeSyncAttemptFinished
                && homeProfileLoading != null) {
            homeProfileLoading.setText(homeSyncLastFailed
                    ? "Hồ sơ chưa được lưu trên thiết bị."
                    : "Không có dữ liệu hồ sơ đã lưu.");
        }
    }

    private void removeHomeDataObservers() {
        cancelChatFilterTransition();
        cancelChatFilterIndicatorAnimation();
        if (homeConversationsSource != null && homeConversationsObserver != null) {
            homeConversationsSource.removeObserver(homeConversationsObserver);
        }
        if (homeFriendsSource != null && homeFriendsObserver != null) {
            homeFriendsSource.removeObserver(homeFriendsObserver);
        }
        if (homeIncomingFriendsSource != null && homeIncomingFriendsObserver != null) {
            homeIncomingFriendsSource.removeObserver(homeIncomingFriendsObserver);
        }
        if (homeProfileSource != null && homeProfileObserver != null) {
            homeProfileSource.removeObserver(homeProfileObserver);
        }
        homeConversationsSource = null;
        homeConversationsObserver = null;
        homeFriendsSource = null;
        homeFriendsObserver = null;
        homeIncomingFriendsSource = null;
        homeIncomingFriendsObserver = null;
        homeProfileSource = null;
        homeProfileObserver = null;
        homeConversationList = null;
        homeConversationResult = null;
        homeIncomingFriendList = null;
        homeFriendList = null;
        homeProfileContent = null;
        homeProfileLoading = null;
        cachedHomeConversations = null;
        cachedHomeFriends = null;
        cachedHomeIncomingFriends = null;
        cachedHomeProfile = null;
    }

    private void removeConversationMessagesObserver() {
        conversationViewGeneration++;
        cancelConversationHistorySearch();
        if (conversationMessagesSource != null && conversationMessagesObserver != null) {
            conversationMessagesSource.removeObserver(conversationMessagesObserver);
        }
        conversationMessagesSource = null;
        conversationMessagesObserver = null;
        if (conversationOutboxSource != null && conversationOutboxObserver != null) {
            conversationOutboxSource.removeObserver(conversationOutboxObserver);
        }
        conversationOutboxSource = null;
        conversationOutboxObserver = null;
        pendingConversationMessages.clear();
        lastRenderedPendingCount = 0;
        conversationOlderPageLoading = false;
        conversationOlderAttemptedBefore = 0;
        conversationHistoryHasMore = true;
    }

    private void removeProfileDestinationObserver() {
        if (profileDestinationSource != null && profileDestinationObserver != null) {
            profileDestinationSource.removeObserver(profileDestinationObserver);
        }
        profileDestinationSource = null;
        profileDestinationObserver = null;
    }

    private View friendRow(Models.Friend friend, boolean incoming) {
        LinearLayout row = Ui.row(this, 0);
        row.setBackgroundColor(getColor(R.color.surface));
        row.setPadding(Ui.dp(this, 20), Ui.dp(this, 12), Ui.dp(this, 16), Ui.dp(this, 12));
        row.setMinimumHeight(Ui.dp(this, 84));

        TextView avatar = homeListAvatar(friend.displayName);
        LinearLayout.LayoutParams avatarParams = new LinearLayout.LayoutParams(
                Ui.dp(this, 52), Ui.dp(this, 52));
        avatarParams.rightMargin = Ui.dp(this, 16);
        row.addView(avatar, avatarParams);

        LinearLayout detail = Ui.column(this, 2);
        TextView name = Ui.titleSmall(this, friend.displayName);
        name.setMaxLines(1);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        TextView handle = Ui.muted(this, "@" + friend.handle);
        handle.setMaxLines(1);
        handle.setEllipsize(android.text.TextUtils.TruncateAt.END);
        detail.addView(name, Ui.matchWidthWrap());
        detail.addView(handle, Ui.matchWidthWrap());
        row.addView(detail, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        if (incoming) {
            Button accept = friendRequestActionButton("OK", R.drawable.bg_friend_request_accept);
            Button reject = friendRequestActionButton("Xoá", R.drawable.bg_danger);
            LinearLayout.LayoutParams acceptParams = Ui.wrap();
            acceptParams.leftMargin = Ui.dp(this, 8);
            row.addView(accept, acceptParams);
            LinearLayout.LayoutParams rejectParams = Ui.wrap();
            rejectParams.leftMargin = Ui.dp(this, 4);
            row.addView(reject, rejectParams);
            accept.setOnClickListener(view -> friendActionThenRefresh(friend.userId, "accept"));
            reject.setOnClickListener(view -> friendActionThenRefresh(friend.userId, "reject"));
        } else {
            applyHomeRowInteraction(row);
            row.setContentDescription("Mở đoạn chat với " + friend.displayName + ", @" + friend.handle);
            row.setOnClickListener(view -> openChatWithFriend(friend));
        }
        return row;
    }

    private Button friendRequestActionButton(String label, int backgroundResource) {
        int minimumWidth = Ui.dp(this, 64);
        int minimumHeight = Ui.dp(this, 48);
        Button button = new CompactFriendRequestButton(this, minimumWidth, minimumHeight);
        button.setText(label);
        button.setTransformationMethod(null);
        button.setTypeface(android.graphics.Typeface.create(
                "sans-serif", android.graphics.Typeface.NORMAL));
        button.setTextSize(16);
        button.setTextColor(getColor(R.color.on_primary));
        button.setGravity(Gravity.CENTER);
        button.setMinWidth(minimumWidth);
        button.setMinHeight(minimumHeight);
        button.setPadding(Ui.dp(this, 4), Ui.dp(this, 4), Ui.dp(this, 4), Ui.dp(this, 4));
        button.setBackgroundResource(backgroundResource);
        return button;
    }

    private static final class CompactFriendRequestButton extends Button {
        private final int minimumWidth;
        private final int minimumHeight;

        CompactFriendRequestButton(Context context, int minimumWidth, int minimumHeight) {
            super(context);
            this.minimumWidth = minimumWidth;
            this.minimumHeight = minimumHeight;
        }

        @Override
        protected int getSuggestedMinimumWidth() {
            return minimumWidth;
        }

        @Override
        protected int getSuggestedMinimumHeight() {
            return minimumHeight;
        }
    }

    private TextView homeListState(String message) {
        TextView state = Ui.muted(this, message);
        state.setBackgroundColor(getColor(R.color.surface));
        state.setPadding(Ui.dp(this, 20), Ui.dp(this, 20), Ui.dp(this, 20), Ui.dp(this, 20));
        state.setMinHeight(Ui.dp(this, 72));
        state.setGravity(Gravity.CENTER_VERTICAL);
        return state;
    }

    private TextView homeListAvatar(String displayName) {
        TextView avatar = new TextView(this);
        avatar.setText(homeListInitials(displayName));
        avatar.setTextColor(getColor(R.color.primary_dark));
        avatar.setTextSize(16);
        avatar.setTypeface(android.graphics.Typeface.create(
                "sans-serif-medium", android.graphics.Typeface.NORMAL));
        avatar.setGravity(Gravity.CENTER);
        avatar.setBackgroundResource(R.drawable.bg_avatar_circle);
        avatar.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return avatar;
    }

    private String homeListInitials(String displayName) {
        String normalized = displayName == null ? "" : displayName.trim();
        String[] words = normalized.split("\\s+");
        String initials;
        if (words.length > 1) {
            initials = words[0].substring(0, 1) + words[1].substring(0, 1);
        } else if (!normalized.isEmpty()) {
            int end = normalized.offsetByCodePoints(0, Math.min(2, normalized.codePointCount(0, normalized.length())));
            initials = normalized.substring(0, end);
        } else {
            initials = "?";
        }
        return initials.toUpperCase(Locale.ROOT);
    }

    private void applyHomeRowInteraction(View row) {
        android.util.TypedValue selectableBackground = new android.util.TypedValue();
        if (getTheme().resolveAttribute(android.R.attr.selectableItemBackground,
                selectableBackground, true)) {
            row.setBackgroundResource(selectableBackground.resourceId);
        }
        row.setClickable(true);
        row.setFocusable(true);
    }

    private void showProfilePanel(LinearLayout content) {
        removeHomeDataObservers();
        TextView loading = Ui.muted(this, "Đang tải hồ sơ…");
        loading.setPadding(Ui.dp(this, 20), Ui.dp(this, 12), Ui.dp(this, 20), Ui.dp(this, 12));
        content.addView(loading, Ui.matchWidthWrap());
        homeProfileContent = content;
        homeProfileLoading = loading;
        cachedHomeProfile = null;
        String accountId = currentAccountId();
        if (accountId == null) return;
        homeProfileSource = chatRepository.observeProfile(accountId);
        homeProfileObserver = loaded -> {
            cachedHomeProfile = loaded;
            if (loaded != null) {
                profile = loaded;
                adoptOwnAvatarVersion(loaded);
                if (homeProfileContent == content) {
                    content.removeAllViews();
                    renderProfileHome(content, loaded);
                    homeProfileLoading = null;
                }
            } else if (homeSyncAttemptFinished && homeProfileContent == content) {
                loading.setText(homeSyncLastFailed
                        ? "Hồ sơ chưa được lưu trên thiết bị."
                        : "Không có dữ liệu hồ sơ đã lưu.");
            }
        };
        homeProfileSource.observeForever(homeProfileObserver);
    }

    private void renderProfileHome(LinearLayout content, Models.Profile loaded) {
        LinearLayout identityHeader = Ui.column(this, 0);
        identityHeader.setBackgroundColor(getColor(R.color.surface));
        identityHeader.setGravity(Gravity.CENTER_HORIZONTAL);
        identityHeader.setPadding(Ui.dp(this, 16), Ui.dp(this, 20),
                Ui.dp(this, 16), Ui.dp(this, 20));
        FrameLayout avatar = createProfileAvatar(loaded, 112);
        identityHeader.addView(avatar, new LinearLayout.LayoutParams(Ui.dp(this, 112), Ui.dp(this, 112)));

        TextView name = Ui.titleSmall(this, loaded.displayName);
        name.setTextSize(24);
        name.setGravity(Gravity.CENTER);
        name.setMaxLines(1);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        name.setMaxWidth(Math.max(Ui.dp(this, 4),
                getResources().getDisplayMetrics().widthPixels - Ui.dp(this, 64)));
        identityHeader.addView(name, Ui.marginTop(this, Ui.matchWidthWrap(), 12));
        content.addView(identityHeader, Ui.matchWidthWrap());
        addProfileDivider(content);

        TextView accountHeading = Ui.sectionTitle(this, "Tài khoản");
        accountHeading.setBackgroundColor(getColor(R.color.canvas));
        accountHeading.setPadding(Ui.dp(this, 20), Ui.dp(this, 12), Ui.dp(this, 20), Ui.dp(this, 8));
        content.addView(accountHeading, Ui.matchWidthWrap());

        LinearLayout accountActions = Ui.column(this, 0);
        accountActions.setBackgroundColor(getColor(R.color.surface));
        accountActions.addView(profileActionRow(R.drawable.ic_nav_profile, "Thông tin cá nhân",
                "", () -> navigateToProfileDestination(ProfileDestination.PERSONAL_INFO)),
                Ui.matchWidthWrap());
        addProfileDivider(accountActions);
        accountActions.addView(profileActionRow(R.drawable.ic_security, "Tài khoản và bảo mật",
                "", () -> navigateToProfileDestination(ProfileDestination.ACCOUNT_SECURITY)),
                Ui.matchWidthWrap());
        addProfileDivider(accountActions);
        accountActions.addView(profileActionRow(R.drawable.ic_devices, "Thiết bị và đồng bộ khóa",
                "",
                () -> navigateToProfileDestination(ProfileDestination.DEVICES)), Ui.matchWidthWrap());
        addProfileDivider(accountActions);
        content.addView(accountActions, Ui.matchWidthWrap());
    }

    private void addProfileDivider(LinearLayout container) {
        View divider = new View(this);
        divider.setBackgroundColor(getColor(R.color.chat_divider));
        container.addView(divider, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 4)));
    }

    private TextView profileSectionHeading(String text) {
        TextView heading = Ui.sectionTitle(this, text);
        heading.setBackgroundColor(getColor(R.color.canvas));
        heading.setPadding(Ui.dp(this, 20), Ui.dp(this, 12), Ui.dp(this, 20), Ui.dp(this, 8));
        return heading;
    }

    private View profileSecurityStatusRow(String title, String summary) {
        LinearLayout row = Ui.column(this, 4);
        row.setPadding(Ui.dp(this, 20), Ui.dp(this, 16), Ui.dp(this, 20), Ui.dp(this, 16));
        row.setMinimumHeight(Ui.dp(this, 72));
        row.addView(Ui.titleSmall(this, title), Ui.matchWidthWrap());
        TextView detail = Ui.muted(this, summary);
        detail.setMaxLines(3);
        detail.setEllipsize(android.text.TextUtils.TruncateAt.END);
        row.addView(detail, Ui.matchWidthWrap());
        return row;
    }

    private View profileSecurityStatusActionRow(String title, String summary, Runnable action) {
        LinearLayout row = Ui.row(this, 0);
        android.util.TypedValue selectableBackground = new android.util.TypedValue();
        if (getTheme().resolveAttribute(android.R.attr.selectableItemBackground,
                selectableBackground, true)) {
            row.setBackgroundResource(selectableBackground.resourceId);
        }
        row.setPadding(Ui.dp(this, 20), Ui.dp(this, 16), Ui.dp(this, 20), Ui.dp(this, 16));
        row.setMinimumHeight(Ui.dp(this, 72));
        row.setClickable(true);
        row.setFocusable(true);

        LinearLayout labels = Ui.column(this, 4);
        labels.addView(Ui.titleSmall(this, title), Ui.matchWidthWrap());
        TextView detail = Ui.muted(this, summary);
        detail.setMaxLines(3);
        detail.setEllipsize(android.text.TextUtils.TruncateAt.END);
        labels.addView(detail, Ui.matchWidthWrap());
        row.addView(labels, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        TextView arrow = Ui.muted(this, "›");
        arrow.setTextSize(28);
        arrow.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        row.addView(arrow, Ui.wrap());
        row.setContentDescription(title + ". " + summary);
        row.setOnClickListener(view -> action.run());
        return row;
    }

    private View profileActionRow(int iconResource, String title, String summary, Runnable action) {
        LinearLayout row = Ui.row(this, 14);
        android.util.TypedValue selectableBackground = new android.util.TypedValue();
        if (getTheme().resolveAttribute(android.R.attr.selectableItemBackground,
                selectableBackground, true)) {
            row.setBackgroundResource(selectableBackground.resourceId);
        }
        row.setPadding(Ui.dp(this, 16), Ui.dp(this, 12), Ui.dp(this, 16), Ui.dp(this, 12));
        row.setMinimumHeight(Ui.dp(this, 84));
        row.setClickable(true);
        row.setFocusable(true);

        ImageView icon = new ImageView(this);
        icon.setImageResource(iconResource);
        icon.setColorFilter(getColor(R.color.primary));
        icon.setContentDescription(null);
        icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        row.addView(icon, new LinearLayout.LayoutParams(Ui.dp(this, 28), Ui.dp(this, 28)));

        LinearLayout labels = Ui.column(this, 3);
        labels.addView(Ui.titleSmall(this, title), Ui.matchWidthWrap());
        if (!summary.isEmpty()) {
            TextView description = Ui.muted(this, summary);
            description.setMaxLines(2);
            description.setEllipsize(android.text.TextUtils.TruncateAt.END);
            labels.addView(description, Ui.matchWidthWrap());
        }
        LinearLayout.LayoutParams labelsParams =
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        labelsParams.leftMargin = Ui.dp(this, 20);
        row.addView(labels, labelsParams);

        TextView arrow = Ui.muted(this, "›");
        arrow.setTextSize(28);
        arrow.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        row.addView(arrow, Ui.wrap());
        row.setContentDescription(summary.isEmpty() ? title : title + ". " + summary);
        row.setOnClickListener(view -> action.run());
        return row;
    }

    private View profileCountActionRow(int iconResource, String title, TextView count, Runnable action) {
        LinearLayout row = Ui.row(this, 14);
        android.util.TypedValue selectableBackground = new android.util.TypedValue();
        if (getTheme().resolveAttribute(android.R.attr.selectableItemBackground,
                selectableBackground, true)) {
            row.setBackgroundResource(selectableBackground.resourceId);
        }
        row.setPadding(Ui.dp(this, 16), Ui.dp(this, 12), Ui.dp(this, 16), Ui.dp(this, 12));
        row.setMinimumHeight(Ui.dp(this, 72));
        row.setClickable(true);
        row.setFocusable(true);

        ImageView icon = new ImageView(this);
        icon.setImageResource(iconResource);
        icon.setColorFilter(getColor(R.color.primary));
        icon.setContentDescription(null);
        icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        row.addView(icon, new LinearLayout.LayoutParams(Ui.dp(this, 28), Ui.dp(this, 28)));

        LinearLayout labels = Ui.column(this, 3);
        labels.addView(Ui.titleSmall(this, title), Ui.matchWidthWrap());
        LinearLayout.LayoutParams labelsParams =
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        labelsParams.leftMargin = Ui.dp(this, 20);
        row.addView(labels, labelsParams);

        count.setTextColor(getColor(R.color.primary));
        count.setTextSize(16);
        count.setTypeface(android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL));
        count.setGravity(Gravity.CENTER);
        count.setMinWidth(Ui.dp(this, 24));
        count.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        row.addView(count, Ui.wrap());
        TextView arrow = Ui.muted(this, "›");
        arrow.setTextSize(28);
        arrow.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        row.addView(arrow, Ui.wrap());
        row.setContentDescription(title);
        row.setOnClickListener(view -> action.run());
        return row;
    }

    private FrameLayout createProfileAvatar(Models.Profile loaded, int sizeDp) {
        int size = Ui.dp(this, sizeDp);
        FrameLayout frame = new FrameLayout(this);
        frame.setBackgroundResource(R.drawable.bg_avatar_circle);
        frame.setClipChildren(false);
        frame.setClipToPadding(false);
        ImageView placeholder = new ImageView(this);
        placeholder.setImageResource(R.drawable.ic_avatar_default);
        placeholder.setColorFilter(getColor(R.color.muted_ink));
        placeholder.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        int placeholderInset = Ui.dp(this, 8);
        placeholder.setPadding(placeholderInset, placeholderInset, placeholderInset, placeholderInset);
        placeholder.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        ImageView image = Ui.avatarImage(this);
        image.setBackgroundResource(R.drawable.bg_avatar_circle);
        image.setClipToOutline(true);
        image.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        image.setVisibility(View.GONE);
        frame.addView(placeholder, new FrameLayout.LayoutParams(size, size));
        frame.addView(image, new FrameLayout.LayoutParams(size, size));
        FrameLayout editBadge = new FrameLayout(this);
        GradientDrawable badgeBackground = new GradientDrawable();
        badgeBackground.setShape(GradientDrawable.OVAL);
        badgeBackground.setColor(getColor(R.color.primary));
        badgeBackground.setStroke(Ui.dp(this, 4), getColor(R.color.surface));
        editBadge.setBackground(badgeBackground);
        editBadge.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        ImageView pencil = new ImageView(this);
        pencil.setImageResource(R.drawable.ic_avatar_edit);
        pencil.setColorFilter(Color.WHITE);
        editBadge.addView(pencil, new FrameLayout.LayoutParams(
                Ui.dp(this, 16), Ui.dp(this, 16), Gravity.CENTER));
        int badgeSize = Ui.dp(this, sizeDp >= 100 ? 32 : 28);
        frame.addView(editBadge, new FrameLayout.LayoutParams(
                badgeSize, badgeSize, Gravity.BOTTOM | Gravity.END));
        frame.setClickable(true);
        frame.setFocusable(true);
        frame.setContentDescription("Ảnh đại diện. Chạm để xem hoặc thay đổi ảnh.");
        frame.setOnClickListener(view -> showAvatarOptions(loaded));
        adoptOwnAvatarVersion(loaded);
        if (loaded.hasAvatar) loadOwnAvatar(loaded, image, placeholder);
        return frame;
    }

    private void showAvatarOptions(Models.Profile loaded) {
        if (avatarUploadInProgress) {
            showToast("Ảnh đại diện đang được cập nhật.");
            return;
        }
        avatarReturnDestination = profileDestination == null ? ProfileDestination.OVERVIEW : profileDestination;
        Dialog sheetDialog = new Dialog(this);
        sheetDialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

        LinearLayout sheet = Ui.column(this, 0);
        GradientDrawable background = new GradientDrawable();
        background.setColor(getColor(R.color.surface));
        float corner = Ui.dp(this, 24);
        background.setCornerRadii(new float[] {corner, corner, corner, corner, 0, 0, 0, 0});
        sheet.setBackground(background);
        sheet.setPadding(0, Ui.dp(this, 12), 0, Ui.dp(this, 8));

        View handle = new View(this);
        handle.setBackgroundColor(getColor(R.color.outline));
        LinearLayout.LayoutParams handleParams = new LinearLayout.LayoutParams(Ui.dp(this, 44), Ui.dp(this, 4));
        handleParams.gravity = Gravity.CENTER_HORIZONTAL;
        sheet.addView(handle, handleParams);

        TextView title = Ui.sectionTitle(this, "Ảnh đại diện");
        title.setTextColor(getColor(R.color.primary_dark));
        title.setPadding(Ui.dp(this, 20), Ui.dp(this, 20), Ui.dp(this, 20), Ui.dp(this, 12));
        sheet.addView(title, Ui.matchWidthWrap());
        addAvatarOption(sheet, sheetDialog, R.drawable.ic_nav_profile,
                "Xem ảnh đại diện", () -> showAvatarPreview(loaded));
        addAvatarOptionDivider(sheet);
        addAvatarOption(sheet, sheetDialog, R.drawable.ic_avatar_gallery,
                "Chọn ảnh từ thư viện", () -> openDocument("image/*", PICK_AVATAR));

        sheetDialog.setContentView(sheet);
        sheetDialog.setCanceledOnTouchOutside(true);
        Window window = sheetDialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            window.setDimAmount(0.42f);
            window.setGravity(Gravity.BOTTOM);
            window.setWindowAnimations(R.style.AvatarBottomSheetAnimation);
            window.setNavigationBarColor(getColor(R.color.surface));
            window.getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        }
        sheetDialog.show();
        if (window != null) {
            window.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT);
        }
    }

    private void addAvatarOption(LinearLayout sheet, Dialog dialog, int iconResource,
            String label, Runnable action) {
        LinearLayout row = Ui.row(this, 16);
        row.setPadding(Ui.dp(this, 20), Ui.dp(this, 12), Ui.dp(this, 20), Ui.dp(this, 12));
        row.setMinimumHeight(Ui.dp(this, 64));
        row.setClickable(true);
        row.setFocusable(true);
        ImageView icon = new ImageView(this);
        icon.setImageResource(iconResource);
        icon.setColorFilter(getColor(R.color.muted_ink));
        icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        row.addView(icon, new LinearLayout.LayoutParams(Ui.dp(this, 28), Ui.dp(this, 28)));
        row.addView(Ui.body(this, label), Ui.matchWidthWrap());
        row.setContentDescription(label);
        row.setOnClickListener(view -> {
            dialog.dismiss();
            action.run();
        });
        sheet.addView(row, Ui.matchWidthWrap());
    }

    private void addAvatarOptionDivider(LinearLayout sheet) {
        View divider = new View(this);
        divider.setBackgroundColor(getColor(R.color.chat_divider));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 4));
        params.leftMargin = Ui.dp(this, 64);
        sheet.addView(divider, params);
    }

    private void showAvatarPreview(Models.Profile loaded) {
        FrameLayout avatarFrame = new FrameLayout(this);
        avatarFrame.setBackgroundResource(R.drawable.bg_avatar_circle);
        avatarFrame.setClipToOutline(true);
        ImageView image = new ImageView(this);
        image.setBackgroundResource(R.drawable.bg_avatar_circle);
        image.setContentDescription("Ảnh đại diện hiện tại");
        adoptOwnAvatarVersion(loaded);
        if (loaded.hasAvatar) {
            if (isOwnAvatarBitmapCurrent(loaded)) {
                image.setScaleType(ImageView.ScaleType.CENTER_CROP);
                image.setImageBitmap(ownAvatarBitmap);
            } else {
                image.setScaleType(ImageView.ScaleType.FIT_CENTER);
                image.setImageResource(R.drawable.ic_avatar_default);
                image.setColorFilter(getColor(R.color.muted_ink));
            }
        } else {
            image.setImageResource(R.drawable.ic_avatar_default);
            image.setColorFilter(getColor(R.color.muted_ink));
            image.setScaleType(ImageView.ScaleType.FIT_CENTER);
        }
        avatarFrame.addView(image, new FrameLayout.LayoutParams(
                Ui.dp(this, 232), Ui.dp(this, 232)));

        LinearLayout content = Ui.column(this, 0);
        content.setGravity(Gravity.CENTER_HORIZONTAL);
        content.setPadding(Ui.dp(this, 24), Ui.dp(this, 16), Ui.dp(this, 24), Ui.dp(this, 8));
        content.addView(avatarFrame, new LinearLayout.LayoutParams(Ui.dp(this, 232), Ui.dp(this, 232)));
        AlertDialog preview = new AlertDialog.Builder(this)
                .setTitle("Ảnh đại diện")
                .setView(content)
                .setPositiveButton("Đóng", null)
                .create();
        preview.show();
        if (loaded.hasAvatar) {
            loadOwnAvatar(loaded, image, null);
        }
    }

    private void openAvatarCrop(Uri source) {
        cryptoIo.execute(() -> {
            try {
                Bitmap decoded = AvatarImageProcessor.decodeForCrop(getContentResolver(), source);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) {
                        decoded.recycle();
                        return;
                    }
                    new ProfileAvatarCropDialog(this, decoded, this::uploadProfileAvatar).show();
                });
            } catch (Exception exception) {
                runOnUiThread(() -> showToast("Không thể mở ảnh đã chọn. Hãy thử ảnh khác."));
            }
        });
    }

    private void showProfileDestination(ProfileDestination destination) {
        ScreenDirection direction = destination == ProfileDestination.OVERVIEW && profileDestination != null
                ? ScreenDirection.BACK : ScreenDirection.FORWARD;
        showProfileDestination(destination, direction);
    }

    private void showProfileDestination(ProfileDestination destination, ScreenDirection direction) {
        removeProfileDestinationObserver();
        if (destination == ProfileDestination.OVERVIEW) {
            showHome(Tab.PROFILE, direction);
            return;
        }
        removeGlobalSearchCacheObservers();
        View focused = getCurrentFocus();
        if (focused != null) {
            InputMethodManager input = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
            if (input != null) input.hideSoftInputFromWindow(focused.getWindowToken(), 0);
            focused.clearFocus();
        }
        ScreenSwap swap = beginScreenSwap("profile:" + destination.name(), direction);
        userSearchRequestGeneration++;
        if (pendingUserSearch != null) {
            mainHandler.removeCallbacks(pendingUserSearch);
            pendingUserSearch = null;
        }
        globalSearchField = null;
        selectedConversation = null;
        profileDestination = destination;
        root.requestFocus();

        LinearLayout shell = Ui.column(this, 0);
        LinearLayout toolbar = Ui.row(this, 8);
        toolbar.setBackgroundResource(R.drawable.bg_chat_toolbar);
        toolbar.setPadding(Ui.dp(this, 8), Ui.dp(this, 8), 0, Ui.dp(this, 8));
        ImageButton back = new ImageButton(this);
        back.setImageResource(R.drawable.ic_arrow_back);
        back.setColorFilter(Color.WHITE);
        back.setBackgroundColor(Color.TRANSPARENT);
        back.setContentDescription("Quay lại " + profileDestinationTitle(profileBackDestination(destination)));
        toolbar.addView(back, new LinearLayout.LayoutParams(Ui.dp(this, 48), Ui.dp(this, 48)));
        TextView title = Ui.titleSmall(this, profileDestinationTitle(destination));
        title.setTextColor(Color.WHITE);
        toolbar.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        final Button toolbarSave = isProfileFieldEditor(destination) ? Ui.textButton(this, "LƯU") : null;
        Runnable[] saveAction = {null};
        if (toolbarSave != null) {
            toolbarSave.setTextColor(getColor(R.color.on_primary));
            toolbarSave.setTypeface(android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL));
            toolbarSave.setEnabled(false);
            toolbar.addView(toolbarSave, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(this, 48)));
            toolbarSave.setOnClickListener(view -> {
                if (saveAction[0] != null) saveAction[0].run();
            });
        }
        shell.addView(toolbar, Ui.matchWidthWrap());
        back.setOnClickListener(view -> navigateBackFromProfileDestination());

        ScrollView scroll = new ScrollView(this);
        hideScrollbars(scroll);
        scroll.setClipToPadding(false);
        boolean fullWidthProfilePage = destination == ProfileDestination.PERSONAL_INFO
                || destination == ProfileDestination.ACCOUNT_SECURITY
                || destination == ProfileDestination.DEVICE_SESSIONS
                || destination == ProfileDestination.DEVICES;
        boolean flatProfileEditorPage = isProfileFieldEditor(destination)
                || destination == ProfileDestination.UPDATE_PHONE
                || destination == ProfileDestination.VERIFY_PHONE
                || destination == ProfileDestination.CHANGE_PASSWORD;
        scroll.setFillViewport(flatProfileEditorPage);
        LinearLayout content = Ui.column(this, fullWidthProfilePage || flatProfileEditorPage ? 0 : 10);
        if (fullWidthProfilePage) {
            content.setBackgroundColor(getColor(R.color.canvas));
            content.setPadding(0, 0, 0, Ui.dp(this, 24));
        } else if (flatProfileEditorPage) {
            content.setBackgroundColor(getColor(R.color.canvas));
            content.setPadding(0, 0, 0, Ui.dp(this, 24));
        } else {
            content.setPadding(Ui.dp(this, 16), 0, Ui.dp(this, 16), Ui.dp(this, 24));
        }
        scroll.addView(content, Ui.matchWidthWrap());
        shell.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        root.addView(shell, Ui.match());
        finishScreenSwap(swap);

        if (destination == ProfileDestination.DEVICES) {
            TextView deviceSyncHelp = Ui.body(this,
                    "Duyệt thiết bị mới để chuyển khóa trò chuyện. Thiết bị chưa được duyệt sẽ không đọc được lịch sử.");
            deviceSyncHelp.setPadding(Ui.dp(this, 20), Ui.dp(this, 12), Ui.dp(this, 20), Ui.dp(this, 4));
            content.addView(deviceSyncHelp, Ui.matchWidthWrap());
            renderPendingDeviceSyncRequests(content);
            renderDeviceSessions(content, true);
        } else if (destination == ProfileDestination.DEVICE_SESSIONS) {
            renderDeviceSessions(content, false);
        } else if (destination == ProfileDestination.DEVICE_SYNC) {
            renderPendingDeviceSyncRequests(content);
        } else if (destination == ProfileDestination.CHANGE_PASSWORD) {
            renderChangePasswordPage(content);
        } else {
            TextView loading = Ui.muted(this, "Đang tải thông tin…");
            content.addView(loading, Ui.matchWidthWrap());
            String accountId = currentAccountId();
            if (accountId == null) {
                content.removeView(loading);
                content.addView(Ui.muted(this, "Hồ sơ chưa có trên thiết bị."), Ui.matchWidthWrap());
            } else {
                boolean[] rendered = {false};
                profileDestinationSource = chatRepository.observeProfile(accountId);
                profileDestinationObserver = loaded -> {
                    boolean allowProfileRefresh = destination == ProfileDestination.PERSONAL_INFO;
                    if (loaded == null || (rendered[0] && !allowProfileRefresh) || profileDestination != destination
                            || !accountId.equals(currentAccountId())) return;
                    rendered[0] = true;
                    profile = loaded;
                    adoptOwnAvatarVersion(loaded);
                    content.removeAllViews();
                    renderProfileDestinationData(destination, content, loaded, toolbarSave, saveAction);
                };
                profileDestinationSource.observeForever(profileDestinationObserver);
                chatRepository.syncProfile(accountId, new ChatRepository.Callback<>() {
                    @Override public void onSuccess(Void ignored) {
                        // The Room observer renders the refreshed snapshot without replacing active inputs.
                    }

                    @Override public void onFailure(Exception failure) {
                        if (profileDestination != destination || rendered[0]
                                || !accountId.equals(currentAccountId())) return;
                        content.removeAllViews();
                        content.addView(Ui.muted(MainActivity.this,
                                "Chưa có hồ sơ lưu trên thiết bị. Kết nối mạng để tải lần đầu."), Ui.matchWidthWrap());
                        Button retry = Ui.secondaryButton(MainActivity.this, "Tải hồ sơ");
                        content.addView(retry, Ui.marginTop(MainActivity.this, Ui.matchWidthWrap(), 12));
                        retry.setOnClickListener(view -> chatRepository.syncProfile(accountId,
                                new ChatRepository.Callback<>() {
                                    @Override public void onSuccess(Void ignoredAgain) { }
                                    @Override public void onFailure(Exception retryFailure) {
                                        if (retryFailure instanceof ApiClient.ApiFailure apiFailure) {
                                            showFailureToast(apiFailure);
                                            handleAuthFailure(apiFailure);
                                        } else showToast("Không thể tải hồ sơ lúc này.");
                                    }
                                }));
                        if (failure instanceof ApiClient.ApiFailure apiFailure) handleAuthFailure(apiFailure);
                    }
                });
            }
        }
    }

    private void renderProfileDestinationData(ProfileDestination destination, LinearLayout content,
            Models.Profile loaded, Button toolbarSave, Runnable[] saveAction) {
        if (destination == ProfileDestination.PERSONAL_INFO) {
            renderPersonalInformation(content, loaded);
        } else if (destination == ProfileDestination.ACCOUNT_SECURITY) {
            renderAccountSecurity(content, loaded);
        } else if (destination == ProfileDestination.UPDATE_PHONE) {
            if (!loaded.pendingPhoneE164.isBlank()) {
                navigateToProfileDestination(ProfileDestination.VERIFY_PHONE);
            } else {
                renderPhoneUpdatePage(content, loaded);
            }
        } else if (destination == ProfileDestination.VERIFY_PHONE) {
            if (loaded.pendingPhoneE164.isBlank()) {
                content.addView(Ui.body(this, "Chưa có mã xác thực đang chờ."), Ui.matchWidthWrap());
                Button updatePhone = Ui.primaryButton(this, "Cập nhật số điện thoại");
                content.addView(updatePhone, Ui.marginTop(this, Ui.matchWidthWrap(), 12));
                updatePhone.setOnClickListener(view -> navigateToProfileDestination(ProfileDestination.UPDATE_PHONE));
            } else {
                renderPendingPhoneVerification(content, loaded.pendingPhoneE164);
            }
        } else if (isProfileFieldEditor(destination)) {
            renderProfileFieldEditor(content, loaded, destination, toolbarSave, saveAction);
        }
    }

    private String profileDestinationTitle(ProfileDestination destination) {
        return switch (destination) {
            case PERSONAL_INFO -> "Thông tin cá nhân";
            case EDIT_DISPLAY_NAME -> "Tên hiển thị";
            case EDIT_BIRTH_DATE -> "Ngày sinh";
            case EDIT_GENDER -> "Giới tính";
            case EDIT_BIO -> "Giới thiệu";
            case UPDATE_PHONE -> "Cập nhật số điện thoại";
            case VERIFY_PHONE -> "Xác thực số điện thoại";
            case ACCOUNT_SECURITY -> "Tài khoản và bảo mật";
            case CHANGE_PASSWORD -> "Đổi mật khẩu";
            case DEVICES -> "Thiết bị và đồng bộ";
            case DEVICE_SESSIONS -> "Thiết bị đang đăng nhập";
            case DEVICE_SYNC -> "Đồng bộ";
            case OVERVIEW -> "Hồ sơ";
        };
    }

    private boolean isProfileFieldEditor(ProfileDestination destination) {
        return destination == ProfileDestination.EDIT_DISPLAY_NAME
                || destination == ProfileDestination.EDIT_BIRTH_DATE
                || destination == ProfileDestination.EDIT_GENDER
                || destination == ProfileDestination.EDIT_BIO;
    }

    private ProfileDestination profileBackDestination(ProfileDestination destination) {
        if (!profileDestinationHistory.isEmpty()) return profileDestinationHistory.peek();
        return switch (destination) {
            case EDIT_DISPLAY_NAME, EDIT_BIRTH_DATE, EDIT_GENDER, EDIT_BIO -> ProfileDestination.PERSONAL_INFO;
            case UPDATE_PHONE, VERIFY_PHONE -> phoneVerificationReturnDestination;
            case CHANGE_PASSWORD, DEVICE_SESSIONS, DEVICE_SYNC -> ProfileDestination.ACCOUNT_SECURITY;
            default -> ProfileDestination.OVERVIEW;
        };
    }

    private void navigateToProfileDestination(ProfileDestination destination) {
        if (destination == ProfileDestination.OVERVIEW) {
            showProfileDestination(destination);
            return;
        }
        if (profileDestination != null && profileDestination != destination) {
            profileDestinationHistory.push(profileDestination);
        }
        showProfileDestination(destination);
    }

    private void navigateBackFromProfileDestination() {
        ProfileDestination previous = profileDestinationHistory.isEmpty()
                ? profileBackDestination(profileDestination)
                : profileDestinationHistory.pop();
        showProfileDestination(previous, ScreenDirection.BACK);
    }

    private void returnToProfileDestination(ProfileDestination destination) {
        if (destination != profileDestination) {
            boolean found = false;
            while (!profileDestinationHistory.isEmpty()) {
                if (profileDestinationHistory.pop() == destination) {
                    found = true;
                    break;
                }
            }
            if (!found) profileDestinationHistory.clear();
        }
        showProfileDestination(destination);
    }

    private void renderPersonalInformation(LinearLayout content, Models.Profile loaded) {
        FrameLayout avatar = createProfileAvatar(loaded, 112);
        LinearLayout hero = Ui.column(this, 8);
        hero.setBackgroundColor(getColor(R.color.surface));
        hero.setGravity(Gravity.CENTER_HORIZONTAL);
        hero.setPadding(Ui.dp(this, 16), Ui.dp(this, 20), Ui.dp(this, 16), Ui.dp(this, 20));
        hero.addView(avatar, new LinearLayout.LayoutParams(Ui.dp(this, 112), Ui.dp(this, 112)));
        TextView name = Ui.titleSmall(this, loaded.displayName);
        name.setTextSize(24);
        name.setGravity(Gravity.CENTER);
        name.setMaxLines(1);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        hero.addView(name, Ui.matchWidthWrap());
        content.addView(hero, Ui.matchWidthWrap());

        LinearLayout details = Ui.column(this, 0);
        details.setBackgroundColor(getColor(R.color.surface));
        LinearLayout.LayoutParams detailsParams = Ui.matchWidthWrap();
        detailsParams.topMargin = Ui.dp(this, 12);
        content.addView(details, detailsParams);
        details.addView(personalInfoRow("Tên hiển thị", loaded.displayName, true,
                () -> navigateToProfileDestination(ProfileDestination.EDIT_DISPLAY_NAME)), Ui.matchWidthWrap());
        details.addView(personalInfoRow("Username", "@" + loaded.handle, true, null), Ui.matchWidthWrap());
        details.addView(personalInfoRow("Email", loaded.email, true, null), Ui.matchWidthWrap());
        String phoneValue = !loaded.pendingPhoneE164.isBlank()
                ? "Đang chờ xác thực: " + loaded.pendingPhoneE164
                : loaded.phoneE164.isBlank() ? "Chưa cập nhật" : loaded.phoneE164;
        details.addView(personalInfoRow("Số điện thoại", phoneValue, true, () -> {
            phoneVerificationReturnDestination = ProfileDestination.PERSONAL_INFO;
            navigateToProfileDestination(ProfileDestination.UPDATE_PHONE);
        }), Ui.matchWidthWrap());
        details.addView(personalInfoRow("Ngày sinh", profileBirthDateLabel(loaded.birthDate), true,
                () -> navigateToProfileDestination(ProfileDestination.EDIT_BIRTH_DATE)), Ui.matchWidthWrap());
        details.addView(personalInfoRow("Giới tính", genderLabel(loaded.gender), true,
                () -> navigateToProfileDestination(ProfileDestination.EDIT_GENDER)), Ui.matchWidthWrap());
        details.addView(personalInfoBioRow(loaded.bio,
                () -> navigateToProfileDestination(ProfileDestination.EDIT_BIO)), Ui.matchWidthWrap());
    }

    private View personalInfoRow(String label, String value, boolean showDivider, Runnable action) {
        LinearLayout column = Ui.column(this, 0);
        LinearLayout row = Ui.row(this, 12);
        if (action != null) {
            android.util.TypedValue selectableBackground = new android.util.TypedValue();
            if (getTheme().resolveAttribute(android.R.attr.selectableItemBackground,
                    selectableBackground, true)) {
                row.setBackgroundResource(selectableBackground.resourceId);
            }
            row.setClickable(true);
            row.setFocusable(true);
            row.setOnClickListener(view -> action.run());
        }
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(Ui.dp(this, 20), Ui.dp(this, 16), Ui.dp(this, 20), Ui.dp(this, 16));
        row.setMinimumHeight(Ui.dp(this, 60));
        TextView labelView = Ui.muted(this, label);
        row.addView(labelView, new LinearLayout.LayoutParams(Ui.dp(this, 112), ViewGroup.LayoutParams.WRAP_CONTENT));
        TextView valueView = Ui.body(this, value == null || value.isBlank() ? "Chưa cập nhật" : value);
        valueView.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        valueView.setMaxLines(2);
        valueView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        row.addView(valueView, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        column.addView(row, Ui.matchWidthWrap());
        if (showDivider) addProfileDivider(column);
        return column;
    }

    private View personalInfoBioRow(String bio, Runnable action) {
        LinearLayout column = Ui.column(this, 0);
        android.util.TypedValue selectableBackground = new android.util.TypedValue();
        if (getTheme().resolveAttribute(android.R.attr.selectableItemBackground,
                selectableBackground, true)) {
            column.setBackgroundResource(selectableBackground.resourceId);
        }
        column.setClickable(true);
        column.setFocusable(true);
        column.setOnClickListener(view -> action.run());
        column.setPadding(Ui.dp(this, 20), Ui.dp(this, 16), Ui.dp(this, 12), Ui.dp(this, 16));
        TextView label = Ui.muted(this, "Giới thiệu");
        label.setOnClickListener(view -> action.run());
        column.addView(label, Ui.matchWidthWrap());

        ScrollView bioScroll = new ScrollView(this);
        hideScrollbars(bioScroll);
        bioScroll.setFillViewport(false);
        bioScroll.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        TextView value = Ui.body(this, bio == null || bio.isBlank() ? "Chưa có" : bio);
        value.setGravity(Gravity.START | Gravity.TOP);
        value.setOnClickListener(view -> action.run());
        bioScroll.addView(value, Ui.matchWidthWrap());
        bioScroll.setOnClickListener(view -> action.run());
        LinearLayout.LayoutParams scrollParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 88));
        scrollParams.topMargin = Ui.dp(this, 8);
        column.addView(bioScroll, scrollParams);
        addProfileDivider(column);
        return column;
    }

    private void renderProfileFieldEditor(
            LinearLayout content,
            Models.Profile loaded,
            ProfileDestination destination,
            Button saveButton,
            Runnable[] saveAction) {
        switch (destination) {
            case EDIT_DISPLAY_NAME -> {
                EditText input = createFlatProfileInput("Tên hiển thị",
                        InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS);
                input.setSingleLine(true);
                input.setFilters(new InputFilter[] {new InputFilter.LengthFilter(80)});
                input.setText(loaded.displayName);
                input.setSelection(input.length());
                input.setImeOptions(EditorInfo.IME_ACTION_DONE);
                content.addView(input, profileSingleLineInputParams());
                addProfileDivider(content);
                saveAction[0] = () -> {
                    String value = input.getText().toString().trim();
                    if (value.isEmpty()) {
                        showToast("Tên hiển thị không được để trống.");
                        return;
                    }
                    saveProfileField(destination, value, "Đã cập nhật tên hiển thị.", saveButton);
                };
            }
            case EDIT_BIRTH_DATE -> {
                LocalDate[] selectedDate = {parseProfileDate(loaded.birthDate)};
                LinearLayout dateRow = Ui.row(this, 0);
                dateRow.setGravity(Gravity.CENTER_VERTICAL);
                dateRow.setBackgroundColor(getColor(R.color.surface));
                dateRow.setPadding(Ui.dp(this, 20), 0, Ui.dp(this, 12), 0);
                dateRow.setMinimumHeight(Ui.dp(this, 60));
                EditText date = createFlatProfileInput("Chọn ngày sinh", InputType.TYPE_CLASS_TEXT);
                date.setText(birthDateButtonLabel(selectedDate[0]));
                date.setFocusable(false);
                date.setFocusableInTouchMode(false);
                date.setCursorVisible(false);
                date.setBackgroundColor(Color.TRANSPARENT);
                date.setPadding(0, Ui.dp(this, 8), Ui.dp(this, 8), Ui.dp(this, 8));
                dateRow.addView(date, new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.MATCH_PARENT, 1));
                ImageButton calendar = new ImageButton(this);
                calendar.setImageResource(R.drawable.ic_calendar);
                calendar.setColorFilter(getColor(R.color.primary));
                calendar.setBackgroundColor(Color.TRANSPARENT);
                calendar.setContentDescription("Chọn ngày sinh");
                dateRow.addView(calendar, new LinearLayout.LayoutParams(
                        Ui.dp(this, 48), Ui.dp(this, 48)));
                content.addView(dateRow, Ui.matchWidthWrap());
                addProfileDivider(content);
                View.OnClickListener showPicker = view -> showBirthDatePicker(selectedDate, date);
                dateRow.setOnClickListener(showPicker);
                date.setOnClickListener(showPicker);
                calendar.setOnClickListener(showPicker);
                saveAction[0] = () -> saveProfileField(destination,
                        selectedDate[0] == null ? null : selectedDate[0].toString(),
                        "Đã cập nhật ngày sinh.", saveButton);
            }
            case EDIT_GENDER -> {
                String[] values = {"MALE", "FEMALE"};
                String[] labels = {"Nam", "Nữ"};
                String[] selectedGender = {loaded.gender};
                RadioGroup group = new RadioGroup(this);
                group.setOrientation(LinearLayout.VERTICAL);
                group.setBackgroundColor(getColor(R.color.surface));
                for (int index = 0; index < values.length; index++) {
                    RadioButton option = new RadioButton(this);
                    option.setText(labels[index]);
                    option.setTextColor(getColor(R.color.ink));
                    option.setTextSize(16);
                    option.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
                    option.setButtonDrawable(null);
                    option.setPadding(Ui.dp(this, 20), 0, Ui.dp(this, 20), 0);
                    option.setCompoundDrawablePadding(Ui.dp(this, 12));
                    option.setId(View.generateViewId());
                    boolean isSelected = values[index].equals(selectedGender[0]);
                    option.setBackgroundColor(getColor(isSelected ? R.color.primary_soft : R.color.surface));
                    option.setCompoundDrawablesRelativeWithIntrinsicBounds(
                            0, 0, isSelected ? R.drawable.ic_check_mark : 0, 0);
                    option.setChecked(isSelected);
                    option.setTag(values[index]);
                    group.addView(option, new RadioGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 60)));
                    if (index < values.length - 1) addProfileDivider(group);
                }
                group.setOnCheckedChangeListener((radioGroup, checkedId) -> {
                    RadioButton selected = radioGroup.findViewById(checkedId);
                    if (selected != null) selectedGender[0] = (String) selected.getTag();
                    for (int index = 0; index < radioGroup.getChildCount(); index++) {
                        View child = radioGroup.getChildAt(index);
                        if (child instanceof RadioButton option) {
                            boolean isSelected = option.getId() == checkedId;
                            option.setBackgroundColor(getColor(isSelected
                                    ? R.color.primary_soft : R.color.surface));
                            option.setCompoundDrawablesRelativeWithIntrinsicBounds(
                                    0, 0, isSelected ? R.drawable.ic_check_mark : 0, 0);
                        }
                    }
                });
                content.addView(group, Ui.matchWidthWrap());
                addProfileDivider(content);
                saveAction[0] = () -> saveProfileField(destination,
                        selectedGender[0] == null || selectedGender[0].isBlank() ? null : selectedGender[0],
                        "Đã cập nhật giới tính.", saveButton);
            }
            case EDIT_BIO -> {
                EditText bio = createFlatProfileInput("Thêm giới thiệu bản thân",
                        InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                                | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
                bio.setBackgroundColor(getColor(R.color.surface));
                bio.setText(loaded.bio);
                bio.setMinLines(4);
                bio.setGravity(Gravity.TOP | Gravity.START);
                bio.setPadding(Ui.dp(this, 20), Ui.dp(this, 16), Ui.dp(this, 20), Ui.dp(this, 12));
                bio.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
                bio.setFilters(new InputFilter[] {new InputFilter.LengthFilter(280)});
                ScrollView bioViewport = new ScrollView(this);
                hideScrollbars(bioViewport);
                bioViewport.setFillViewport(false);
                bioViewport.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
                bioViewport.setBackgroundColor(getColor(R.color.surface));
                bioViewport.addView(bio, new ScrollView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                TextView characterCount = Ui.muted(this, bio.length() + "/280");
                characterCount.setGravity(Gravity.END);
                characterCount.setBackgroundColor(getColor(R.color.surface));
                characterCount.setPadding(Ui.dp(this, 20), Ui.dp(this, 4),
                        Ui.dp(this, 20), Ui.dp(this, 12));
                LinearLayout.LayoutParams bioViewportParams = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 104));
                content.addView(bioViewport, bioViewportParams);
                content.addView(characterCount, Ui.matchWidthWrap());
                bio.addTextChangedListener(new TextWatcher() {
                    @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
                    @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                        characterCount.setText(bio.length() + "/280");
                    }
                    @Override public void afterTextChanged(Editable editable) { }
                });
                saveAction[0] = () -> saveProfileField(destination, bio.getText().toString(),
                        "Đã cập nhật giới thiệu.", saveButton);
            }
            default -> { }
        }
        saveButton.setEnabled(saveAction[0] != null);
    }

    private EditText createFlatProfileInput(String hint, int inputType) {
        EditText input = new EditText(this);
        input.setHint(hint);
        input.setTextColor(getColor(R.color.ink));
        input.setHintTextColor(getColor(R.color.muted_ink));
        input.setTextSize(16);
        input.setInputType(inputType);
        input.setTypeface(android.graphics.Typeface.create(
                "sans-serif", android.graphics.Typeface.NORMAL));
        input.setBackgroundColor(getColor(R.color.surface));
        input.setPadding(Ui.dp(this, 20), Ui.dp(this, 8), Ui.dp(this, 20), Ui.dp(this, 8));
        input.setMinHeight(Ui.dp(this, 60));
        return input;
    }

    private LinearLayout.LayoutParams profileSingleLineInputParams() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 60));
    }

    private LinearLayout.LayoutParams profileTallInputParams() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 72));
    }

    private void saveProfileField(
            ProfileDestination destination,
            String value,
            String successMessage,
            Button saveButton) {
        String accountId = currentAccountId();
        long generation = accountId == null ? -1 : chatRepository.generationForAccount(accountId);
        setLoading(saveButton, true, "Đang lưu…");
        api.updateProfile(profileApiField(destination), value, new ApiClient.Callback<>() {
            @Override
            public void onSuccess(Models.Profile updated) {
                if (accountId == null || !accountId.equals(currentAccountId())) return;
                saveProfileSnapshot(accountId, generation, updated);
                profile = updated;
                showToast(successMessage);
                if (profileDestination == destination) returnToProfileDestination(ProfileDestination.PERSONAL_INFO);
            }

            @Override
            public void onFailure(ApiClient.ApiFailure failure) {
                if (profileDestination != destination || accountId == null
                        || !accountId.equals(currentAccountId())) return;
                setLoading(saveButton, false, "LƯU");
                showProfileSaveFailure(failure);
                handleAuthFailure(failure);
            }
        });
    }

    private ApiClient.ProfileField profileApiField(ProfileDestination destination) {
        return switch (destination) {
            case EDIT_DISPLAY_NAME -> ApiClient.ProfileField.DISPLAY_NAME;
            case EDIT_BIO -> ApiClient.ProfileField.BIO;
            case EDIT_BIRTH_DATE -> ApiClient.ProfileField.BIRTH_DATE;
            case EDIT_GENDER -> ApiClient.ProfileField.GENDER;
            default -> throw new IllegalArgumentException("Không phải trường hồ sơ có thể chỉnh sửa.");
        };
    }

    private void showProfileSaveFailure(ApiClient.ApiFailure failure) {
        if (!"VALIDATION_FAILED".equals(failure.code()) || failure.fieldErrors().isEmpty()) {
            showFailureToast(failure);
            return;
        }
        if (failure.fieldErrors().size() > 1) {
            showToast("Một số thông tin hồ sơ chưa hợp lệ. Hãy kiểm tra lại.");
            return;
        }
        String field = failure.fieldErrors().keySet().iterator().next();
        String message = switch (field) {
            case "displayName" -> "Tên hiển thị chưa hợp lệ. Hãy kiểm tra lại.";
            case "birthDate" -> "Ngày sinh chưa hợp lệ. Hãy chọn lại ngày.";
            case "gender" -> "Giới tính chưa hợp lệ. Hãy chọn Nam hoặc Nữ.";
            case "bio" -> "Giới thiệu chưa hợp lệ. Tối đa 280 ký tự.";
            default -> "Thông tin hồ sơ chưa hợp lệ. Hãy kiểm tra lại.";
        };
        showToast(message);
    }

    private void renderAccountSecurity(LinearLayout content, Models.Profile loaded) {
        content.addView(profileSectionHeading("Phương thức đăng nhập"), Ui.matchWidthWrap());
        LinearLayout loginMethods = Ui.column(this, 0);
        loginMethods.setBackgroundColor(getColor(R.color.surface));
        loginMethods.addView(profileSecurityStatusRow("Email",
                loaded.email),
                Ui.matchWidthWrap());
        addProfileDivider(loginMethods);
        String phoneStatus = !loaded.pendingPhoneE164.isBlank()
                ? "Đang chờ xác thực: " + loaded.pendingPhoneE164
                : loaded.phoneE164.isBlank() ? "Chưa cập nhật"
                : loaded.phoneVerified ? loaded.phoneE164 : "Chưa xác thực: " + loaded.phoneE164;
        loginMethods.addView(profileSecurityStatusActionRow("Điện thoại", phoneStatus, () -> {
            phoneVerificationReturnDestination = ProfileDestination.ACCOUNT_SECURITY;
            navigateToProfileDestination(ProfileDestination.UPDATE_PHONE);
        }), Ui.matchWidthWrap());
        content.addView(loginMethods, Ui.matchWidthWrap());

        content.addView(profileSectionHeading("Mật khẩu và thiết bị"), Ui.matchWidthWrap());
        LinearLayout securityActions = Ui.column(this, 0);
        securityActions.setBackgroundColor(getColor(R.color.surface));
        View changePasswordRow = profileActionRow(R.drawable.ic_security, "Đổi mật khẩu",
                "", () -> navigateToProfileDestination(ProfileDestination.CHANGE_PASSWORD));
        changePasswordRow.setMinimumHeight(Ui.dp(this, 72));
        securityActions.addView(changePasswordRow, Ui.matchWidthWrap());
        addProfileDivider(securityActions);
        View activeDevicesRow = profileActionRow(R.drawable.ic_devices, "Thiết bị đang đăng nhập",
                "", () -> navigateToProfileDestination(ProfileDestination.DEVICE_SESSIONS));
        activeDevicesRow.setMinimumHeight(Ui.dp(this, 72));
        securityActions.addView(activeDevicesRow, Ui.matchWidthWrap());
        addProfileDivider(securityActions);
        TextView pendingSyncCount = Ui.titleSmall(this, "");
        pendingSyncCount.setVisibility(View.GONE);
        View syncRow = profileCountActionRow(R.drawable.ic_sync, "Đồng bộ", pendingSyncCount,
                () -> navigateToProfileDestination(ProfileDestination.DEVICE_SYNC));
        securityActions.addView(syncRow, Ui.matchWidthWrap());
        content.addView(securityActions, Ui.matchWidthWrap());

        api.pendingDeviceSyncRequests(new ApiClient.Callback<>() {
            @Override
            public void onSuccess(List<Models.PendingDeviceSync> requests) {
                if (profileDestination != ProfileDestination.ACCOUNT_SECURITY) return;
                int count = requests.size();
                pendingSyncCount.setText(count == 0 ? "" : Integer.toString(count));
                pendingSyncCount.setVisibility(count == 0 ? View.GONE : View.VISIBLE);
                syncRow.setContentDescription(count == 0 ? "Đồng bộ"
                        : "Đồng bộ, " + count + " yêu cầu đang chờ");
            }

            @Override
            public void onFailure(ApiClient.ApiFailure failure) {
                handleAuthFailure(failure);
            }
        });
    }

    private void renderChangePasswordPage(LinearLayout content) {
        EditText current = createFlatProfileInput("Mật khẩu hiện tại",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        EditText replacement = createFlatProfileInput("Mật khẩu mới",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        EditText confirmation = createFlatProfileInput("Xác nhận mật khẩu",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        Button save = Ui.primaryButton(this, "Đổi mật khẩu");
        current.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        replacement.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        confirmation.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        content.addView(current, profileTallInputParams());
        addProfileDivider(content);
        content.addView(replacement, profileTallInputParams());
        addProfileDivider(content);
        content.addView(confirmation, profileTallInputParams());
        addProfileDivider(content);
        LinearLayout.LayoutParams saveParams = Ui.matchWidthWrap();
        saveParams.setMargins(Ui.dp(this, 20), Ui.dp(this, 16), Ui.dp(this, 20), 0);
        content.addView(save, saveParams);
        save.setOnClickListener(view -> {
            if (current.getText().length() == 0 || replacement.getText().length() < 12) {
                showToast("Nhập mật khẩu hiện tại và mật khẩu mới ít nhất 12 ký tự.");
                return;
            }
            if (!replacement.getText().toString().equals(confirmation.getText().toString())) {
                showToast("Mật khẩu xác nhận không khớp.");
                return;
            }
            setLoading(save, true, "Đang đổi mật khẩu…");
            api.changePassword(current.getText().toString(), replacement.getText().toString(), new ApiClient.Callback<>() {
                @Override
                public void onSuccess(Session updated) {
                    try {
                        api.saveSession(updated);
                        session = updated;
                        showToast("Đã đổi mật khẩu.");
                        returnToProfileDestination(ProfileDestination.ACCOUNT_SECURITY);
                        connectRealtime();
                        syncCurrentAccount();
                    } catch (Exception exception) {
                        showToast("Đã đổi mật khẩu. Hãy đăng nhập lại.");
                        clearLocalSession();
                    }
                }

                @Override
                public void onFailure(ApiClient.ApiFailure failure) {
                    setLoading(save, false, "Đổi mật khẩu");
                    showFailureToast(failure);
                    handleAuthFailure(failure);
                }
            });
        });
    }

    private void renderPendingPhoneVerification(LinearLayout content, String pendingPhoneE164) {
        LinearLayout verificationPanel = Ui.column(this, 8);
        verificationPanel.setBackgroundColor(getColor(R.color.surface));
        verificationPanel.setPadding(Ui.dp(this, 20), Ui.dp(this, 16), Ui.dp(this, 20), Ui.dp(this, 16));
        verificationPanel.addView(Ui.muted(this,
                "Nhập mã 6 chữ số gửi đến " + pendingPhoneE164 + "."),
                Ui.matchWidthWrap());
        EditText[] codeFields = createPhoneOtpFields();
        LinearLayout codeRow = Ui.row(this, 0);
        codeRow.setGravity(Gravity.CENTER);
        for (int index = 0; index < codeFields.length; index++) {
            LinearLayout.LayoutParams fieldParams = new LinearLayout.LayoutParams(
                    0, Ui.dp(this, 60), 1);
            fieldParams.setMargins(Ui.dp(this, 4), 0, Ui.dp(this, 4), 0);
            codeRow.addView(codeFields[index], fieldParams);
        }
        Button confirm = Ui.primaryButton(this, "Xác nhận");
        Button fillLocalCode = Ui.textButton(this, "Điền mã SMS demo local");
        verificationPanel.addView(codeRow, Ui.marginTop(this, Ui.matchWidthWrap(), 6));
        verificationPanel.addView(confirm, Ui.matchWidthWrap());
        verificationPanel.addView(fillLocalCode, Ui.matchWidthWrap());
        content.addView(verificationPanel, Ui.matchWidthWrap());
        if (profileDestination == ProfileDestination.VERIFY_PHONE) {
            codeFields[0].post(() -> Ui.requestSoftKeyboard(this, codeFields[0]));
        }
        confirm.setOnClickListener(view -> {
            String codeValue = readPhoneOtpCode(codeFields);
            if (!codeValue.matches("[0-9]{6}")) {
                showToast("Nhập mã SMS gồm 6 chữ số.");
                return;
            }
            setLoading(confirm, true, "Đang xác thực…");
            String accountId = currentAccountId();
            api.confirmPhoneVerification(codeValue, new ApiClient.Callback<>() {
                @Override
                public void onSuccess(Void ignored) {
                    if (accountId == null || !accountId.equals(currentAccountId())) return;
                    showToast("Đã cập nhật số điện thoại.");
                    refreshProfileCache();
                    if (profileDestination == ProfileDestination.VERIFY_PHONE
                            || profileDestination == ProfileDestination.ACCOUNT_SECURITY) {
                        ProfileDestination returnTo = phoneVerificationReturnDestination;
                        returnToProfileDestination(returnTo);
                        phoneVerificationReturnDestination = ProfileDestination.PERSONAL_INFO;
                    }
                }

                @Override
                public void onFailure(ApiClient.ApiFailure failure) {
                    if (profileDestination != ProfileDestination.VERIFY_PHONE
                            && profileDestination != ProfileDestination.ACCOUNT_SECURITY) return;
                    setLoading(confirm, false, "Xác nhận");
                    showFailureToast(failure);
                    handleAuthFailure(failure);
                }
            });
        });
        fillLocalCode.setOnClickListener(view -> {
            setLoading(fillLocalCode, true, "Đang lấy SMS demo…");
            api.localDemoPhoneCode(pendingPhoneE164, new ApiClient.Callback<>() {
                @Override
                public void onSuccess(Models.LocalDemoSmsCode message) {
                    setLoading(fillLocalCode, false, "Điền mã SMS demo local");
                    fillPhoneOtpCode(codeFields, message.code);
                    showToast("Đã điền mã SMS demo.");
                }

                @Override
                public void onFailure(ApiClient.ApiFailure failure) {
                    setLoading(fillLocalCode, false, "Điền mã SMS demo local");
                    showFailureToast(failure);
                    handleAuthFailure(failure);
                }
            });
        });
    }

    private void renderPhoneUpdatePage(LinearLayout content, Models.Profile loaded) {
        if (loaded.phoneVerified && !loaded.phoneE164.isBlank()) {
            TextView phoneDescription = Ui.muted(this, "Số điện thoại hiện tại: " + loaded.phoneE164);
            phoneDescription.setPadding(Ui.dp(this, 20), Ui.dp(this, 16), Ui.dp(this, 20), Ui.dp(this, 8));
            content.addView(phoneDescription, Ui.matchWidthWrap());
        }
        EditText phone = createFlatProfileInput("Nhập số điện thoại", InputType.TYPE_CLASS_PHONE);
        Button sendCode = Ui.primaryButton(this, "Gửi mã xác thực SMS");
        content.addView(phone, profileSingleLineInputParams());
        addProfileDivider(content);
        LinearLayout.LayoutParams sendCodeParams = Ui.matchWidthWrap();
        sendCodeParams.setMargins(Ui.dp(this, 20), Ui.dp(this, 16), Ui.dp(this, 20), 0);
        content.addView(sendCode, sendCodeParams);
        sendCode.setOnClickListener(view -> {
            String phoneValue = phone.getText().toString().trim();
            if (phoneValue.isEmpty()) {
                showToast("Nhập số điện thoại trước khi yêu cầu mã.");
                return;
            }
            setLoading(sendCode, true, "Đang gửi SMS…");
            String accountId = currentAccountId();
            api.requestPhoneVerification(phoneValue, new ApiClient.Callback<>() {
                @Override
                public void onSuccess(Models.PhoneVerificationRequest result) {
                    if (accountId == null || !accountId.equals(currentAccountId())) return;
                    refreshProfileCache();
                    if (result.alreadyVerified) {
                        if (profileDestination == ProfileDestination.UPDATE_PHONE) {
                            setLoading(sendCode, false, "Gửi mã xác thực SMS");
                        }
                        showToast("Số điện thoại này đã được xác thực.");
                        return;
                    }
                    showToast("Đã gửi mã SMS demo.");
                    if (profileDestination == ProfileDestination.UPDATE_PHONE) {
                        navigateToProfileDestination(ProfileDestination.VERIFY_PHONE);
                    }
                }

                @Override
                public void onFailure(ApiClient.ApiFailure failure) {
                    if (profileDestination != ProfileDestination.UPDATE_PHONE) return;
                    setLoading(sendCode, false, "Gửi mã xác thực SMS");
                    showFailureToast(failure);
                    handleAuthFailure(failure);
                }
            });
        });
    }

    private EditText[] createPhoneOtpFields() {
        EditText[] fields = new EditText[6];
        for (int index = 0; index < fields.length; index++) {
            final int fieldIndex = index;
            EditText field = new EditText(this);
            field.setInputType(InputType.TYPE_CLASS_NUMBER);
            field.setSingleLine(true);
            field.setTextSize(20);
            field.setGravity(Gravity.CENTER);
            field.setHint("•");
            field.setHintTextColor(getColor(R.color.muted_ink));
            field.setTextColor(getColor(R.color.ink));
            field.setContentDescription("Chữ số " + (index + 1) + " trong mã xác thực");
            field.setPadding(0, Ui.dp(this, 8), 0, Ui.dp(this, 8));
            field.setBackground(createOtpFieldBackground());
            field.setFilters(new InputFilter[] {(source, start, end, dest, dstart, dend) -> {
                String inserted = source.subSequence(start, end).toString();
                if (inserted.isEmpty()) return null;
                if (inserted.length() > 1 && inserted.matches("[0-9]+")) {
                    field.post(() -> fillPhoneOtpCode(fields, inserted, fieldIndex));
                    return inserted.substring(0, 1);
                }
                if (!inserted.isEmpty() && !inserted.matches("[0-9]+")) return "";
                return inserted;
            }});
            field.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
                @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                    if (count > 0 && fieldIndex < fields.length - 1) fields[fieldIndex + 1].requestFocus();
                }
                @Override public void afterTextChanged(Editable editable) { }
            });
            field.setOnKeyListener((view, keyCode, event) -> {
                if (keyCode == android.view.KeyEvent.KEYCODE_DEL
                        && event.getAction() == android.view.KeyEvent.ACTION_DOWN
                        && field.length() == 0 && fieldIndex > 0) {
                    fields[fieldIndex - 1].requestFocus();
                    fields[fieldIndex - 1].setSelection(fields[fieldIndex - 1].length());
                    return true;
                }
                return false;
            });
            fields[index] = field;
        }
        return fields;
    }

    private GradientDrawable createOtpFieldBackground() {
        GradientDrawable background = new GradientDrawable();
        background.setColor(getColor(R.color.surface));
        background.setCornerRadius(0);
        background.setStroke(Ui.dp(this, 4), getColor(R.color.outline));
        return background;
    }

    private String readPhoneOtpCode(EditText[] fields) {
        StringBuilder code = new StringBuilder(fields.length);
        for (EditText field : fields) code.append(field.getText());
        return code.toString();
    }

    private void fillPhoneOtpCode(EditText[] fields, String code) {
        fillPhoneOtpCode(fields, code, 0);
    }

    private void fillPhoneOtpCode(EditText[] fields, String code, int startAt) {
        String digits = code == null ? "" : code.replaceAll("[^0-9]", "");
        for (int index = Math.max(0, startAt); index < fields.length; index++) {
            int digitIndex = index - Math.max(0, startAt);
            fields[index].setText(digitIndex < digits.length()
                    ? digits.substring(digitIndex, digitIndex + 1) : "");
        }
        int next = Math.min(fields.length - 1, Math.max(0, startAt) + digits.length());
        fields[next].requestFocus();
    }

    private void loadOwnAvatar(Models.Profile loaded, ImageView avatarImage, View placeholder) {
        if (loaded == null || !loaded.hasAvatar || loaded.id == null) return;
        String accountId = loaded.id.toString();
        String version = avatarVersion(loaded);
        long generation = chatRepository.generationForAccount(accountId);
        long cacheGeneration = profileAvatarCache.generationForAccount(accountId);
        if (isOwnAvatarBitmapCurrent(loaded)) {
            Bitmap bitmap = ownAvatarBitmap;
            if (ownAvatarBitmapNeedsVersioning) {
                ownAvatarBitmapVersion = version;
                ownAvatarBitmapNeedsVersioning = false;
                cryptoIo.execute(() -> {
                    try {
                        profileAvatarCache.storeBitmap(accountId, version, bitmap, cacheGeneration);
                    } catch (Exception ignored) {
                        // The in-memory image still works; a later online load can repopulate the cache.
                    }
                });
            }
            displayOwnAvatar(bitmap, accountId, version, generation, avatarImage, placeholder);
            return;
        }
        cryptoIo.execute(() -> {
            Bitmap cached = profileAvatarCache.load(accountId, version);
            if (cached != null) {
                runOnUiThread(() -> displayOwnAvatar(
                        cached, accountId, version, generation, avatarImage, placeholder));
            } else {
                runOnUiThread(() -> fetchOwnAvatar(
                        accountId, version, generation, cacheGeneration, avatarImage, placeholder));
            }
        });
    }

    private void fetchOwnAvatar(
            String accountId, String version, long generation, long cacheGeneration,
            ImageView avatarImage, View placeholder) {
        if (!isAvatarRequestCurrent(accountId, version, generation)) return;
        api.profileAvatar(new ApiClient.Callback<>() {
            @Override
            public void onSuccess(byte[] bytes) {
                cryptoIo.execute(() -> {
                    if (chatRepository.generationForAccount(accountId) != generation) return;
                    Bitmap decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
                    if (decoded == null) return;
                    try {
                        profileAvatarCache.store(accountId, version, bytes, cacheGeneration);
                    } catch (Exception ignored) {
                        // Avatar caching is best-effort; it does not block viewing the downloaded image.
                    }
                    runOnUiThread(() -> displayOwnAvatar(
                            decoded, accountId, version, generation, avatarImage, placeholder));
                });
            }

            @Override
            public void onFailure(ApiClient.ApiFailure failure) {
                if (failure.requiresSignIn()) handleAuthFailure(failure);
            }
        });
    }

    private void displayOwnAvatar(
            Bitmap bitmap, String accountId, String version, long generation,
            ImageView avatarImage, View placeholder) {
        if (bitmap == null || bitmap.isRecycled()
                || !isAvatarRequestCurrent(accountId, version, generation)) return;
        ownAvatarBitmap = bitmap;
        ownAvatarBitmapAccountId = accountId;
        ownAvatarBitmapVersion = version;
        ownAvatarBitmapNeedsVersioning = false;
        avatarImage.setColorFilter(null);
        avatarImage.setScaleType(ImageView.ScaleType.CENTER_CROP);
        avatarImage.setImageBitmap(bitmap);
        avatarImage.setVisibility(View.VISIBLE);
        if (placeholder != null) placeholder.setVisibility(View.GONE);
    }

    private boolean isAvatarRequestCurrent(String accountId, String version, long generation) {
        if (accountId == null || !accountId.equals(currentAccountId())
                || chatRepository.generationForAccount(accountId) != generation) return false;
        return profile == null || profile.id == null || !accountId.equals(profile.id.toString())
                || (profile.hasAvatar && version.equals(avatarVersion(profile)));
    }

    private boolean isOwnAvatarBitmapCurrent(Models.Profile loaded) {
        return loaded != null && loaded.id != null && ownAvatarBitmap != null && !ownAvatarBitmap.isRecycled()
                && loaded.id.toString().equals(ownAvatarBitmapAccountId)
                && (ownAvatarBitmapNeedsVersioning || avatarVersion(loaded).equals(ownAvatarBitmapVersion));
    }

    private void adoptOwnAvatarVersion(Models.Profile loaded) {
        if (loaded == null || loaded.id == null) return;
        String accountId = loaded.id.toString();
        if (!accountId.equals(currentAccountId())) return;
        if (ownAvatarBitmapNeedsVersioning && accountId.equals(ownAvatarBitmapAccountId)) return;
        if (!loaded.hasAvatar) {
            profileAvatarCache.clear(accountId);
            clearOwnAvatarMemory(accountId);
        } else if (accountId.equals(ownAvatarBitmapAccountId)
                && !avatarVersion(loaded).equals(ownAvatarBitmapVersion)) {
            clearOwnAvatarMemory(accountId);
        }
    }

    private void clearOwnAvatarMemory(String accountId) {
        if (accountId != null && accountId.equals(ownAvatarBitmapAccountId)) {
            ownAvatarBitmap = null;
            ownAvatarBitmapAccountId = null;
            ownAvatarBitmapVersion = null;
            ownAvatarBitmapNeedsVersioning = false;
        }
    }

    private static String avatarVersion(Models.Profile profile) {
        return profile.avatarUpdatedAt == null ? "" : profile.avatarUpdatedAt.toString();
    }

    private void uploadProfileAvatar(Bitmap croppedBitmap) {
        if (avatarUploadInProgress) return;
        String accountId = currentAccountId();
        avatarUploadInProgress = true;
        showToast("Đang cập nhật ảnh đại diện.");
        cryptoIo.execute(() -> {
            try {
                byte[] jpeg = AvatarImageProcessor.prepare(croppedBitmap);
                api.uploadProfileAvatar(jpeg, new ApiClient.Callback<>() {
                    @Override
                    public void onSuccess(Void ignored) {
                        runOnUiThread(() -> {
                            avatarUploadInProgress = false;
                            if (accountId == null || !accountId.equals(currentAccountId())) return;
                            ownAvatarBitmap = croppedBitmap;
                            ownAvatarBitmapAccountId = accountId;
                            ownAvatarBitmapVersion = null;
                            ownAvatarBitmapNeedsVersioning = true;
                            profileAvatarCache.clear(accountId);
                            showToast("Đã cập nhật ảnh đại diện.");
                            refreshProfileCache();
                            showProfileDestination(avatarReturnDestination);
                        });
                    }

                    @Override
                    public void onFailure(ApiClient.ApiFailure failure) {
                        runOnUiThread(() -> {
                            avatarUploadInProgress = false;
                            showFailureToast(failure);
                            handleAuthFailure(failure);
                        });
                    }
                });
            } catch (Exception exception) {
                runOnUiThread(() -> {
                    avatarUploadInProgress = false;
                    showToast("Không thể xử lý ảnh đại diện. Hãy thử lại.");
                });
            }
        });
    }

    private void confirmRemoveAvatar() {
        new AlertDialog.Builder(this)
                .setTitle("Gỡ ảnh đại diện?")
                .setMessage("Ảnh hiện tại sẽ bị xoá khỏi hồ sơ riêng tư của bạn. Thao tác này không ảnh hưởng đến tệp hoặc tin nhắn mã hoá.")
                .setNegativeButton("Huỷ", null)
                .setPositiveButton("Gỡ ảnh", (dialog, which) -> {
                    String accountId = currentAccountId();
                    api.removeProfileAvatar(new ApiClient.Callback<>() {
                    @Override
                    public void onSuccess(Void ignored) {
                        if (accountId == null || !accountId.equals(currentAccountId())) return;
                        clearOwnAvatarMemory(accountId);
                        profileAvatarCache.clear(accountId);
                        showToast("Đã gỡ ảnh đại diện.");
                        refreshProfileCache();
                        showProfileDestination(ProfileDestination.PERSONAL_INFO);
                    }

                    @Override
                    public void onFailure(ApiClient.ApiFailure failure) {
                        showFailureToast(failure);
                        handleAuthFailure(failure);
                    }
                    });
                })
                .show();
    }

    private void showBirthDatePicker(LocalDate[] selectedBirthDate, TextView birthDate) {
        LocalDate earliest = LocalDate.of(1900, 1, 1);
        LocalDate latest = LocalDate.now().minusDays(1);
        LocalDate initial = selectedBirthDate[0] == null ? LocalDate.now().minusYears(18) : selectedBirthDate[0];
        if (initial.isBefore(earliest)) initial = earliest;
        if (initial.isAfter(latest)) initial = latest;

        NumberPicker dayPicker = new NumberPicker(this);
        dayPicker.setMinValue(1);
        dayPicker.setMaxValue(31);
        dayPicker.setValue(initial.getDayOfMonth());
        dayPicker.setWrapSelectorWheel(false);

        NumberPicker monthPicker = new NumberPicker(this);
        monthPicker.setMinValue(1);
        monthPicker.setMaxValue(12);
        monthPicker.setDisplayedValues(vietnameseMonthLabels(12));
        monthPicker.setValue(initial.getMonthValue());
        monthPicker.setWrapSelectorWheel(false);

        NumberPicker yearPicker = new NumberPicker(this);
        yearPicker.setMinValue(earliest.getYear());
        yearPicker.setMaxValue(latest.getYear());
        yearPicker.setValue(initial.getYear());
        yearPicker.setWrapSelectorWheel(false);

        NumberPicker[] pickers = {dayPicker, monthPicker, yearPicker};
        String[] labels = {"Ngày", "Tháng", "Năm"};
        LinearLayout pickerRow = Ui.row(this, 0);
        pickerRow.setGravity(Gravity.CENTER);
        pickerRow.setPadding(Ui.dp(this, 12), Ui.dp(this, 8), Ui.dp(this, 12), Ui.dp(this, 8));
        for (int index = 0; index < pickers.length; index++) {
            LinearLayout column = Ui.column(this, 0);
            TextView label = Ui.muted(this, labels[index]);
            label.setGravity(Gravity.CENTER);
            NumberPicker picker = pickers[index];
            picker.setId(View.generateViewId());
            label.setLabelFor(picker.getId());
            column.addView(label, Ui.matchWidthWrap());
            column.addView(picker, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            pickerRow.addView(column, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        }

        boolean[] updatingLimits = {false};
        Runnable updatePickerLimits = () -> {
            updatingLimits[0] = true;
            int year = yearPicker.getValue();
            int maxMonth = year == latest.getYear() ? latest.getMonthValue() : 12;
            int month = Math.min(monthPicker.getValue(), maxMonth);
            monthPicker.setDisplayedValues(null);
            monthPicker.setMaxValue(maxMonth);
            monthPicker.setValue(month);
            monthPicker.setDisplayedValues(vietnameseMonthLabels(maxMonth));

            int maxDay = java.time.YearMonth.of(year, monthPicker.getValue()).lengthOfMonth();
            if (year == latest.getYear() && monthPicker.getValue() == latest.getMonthValue()) {
                maxDay = Math.min(maxDay, latest.getDayOfMonth());
            }
            dayPicker.setMaxValue(maxDay);
            if (dayPicker.getValue() > maxDay) dayPicker.setValue(maxDay);
            updatingLimits[0] = false;
        };
        NumberPicker.OnValueChangeListener updateLimits = (picker, oldValue, newValue) -> {
            if (!updatingLimits[0]) updatePickerLimits.run();
        };
        yearPicker.setOnValueChangedListener(updateLimits);
        monthPicker.setOnValueChangedListener(updateLimits);
        updatePickerLimits.run();

        new AlertDialog.Builder(this, R.style.Theme_ChatApp_DatePickerSpinner)
                .setTitle("Chọn ngày sinh")
                .setView(pickerRow)
                .setNegativeButton("HỦY", null)
                .setPositiveButton("XONG", (dialog, which) -> {
                    selectedBirthDate[0] = LocalDate.of(
                            yearPicker.getValue(), monthPicker.getValue(), dayPicker.getValue());
                    birthDate.setText(birthDateButtonLabel(selectedBirthDate[0]));
                })
                .show();
    }

    private String[] vietnameseMonthLabels(int count) {
        String[] labels = new String[count];
        for (int month = 1; month <= count; month++) labels[month - 1] = "Tháng " + month;
        return labels;
    }

    private void showGenderPicker(String[] selectedGender, Button gender, Button clearGender) {
        String[] values = {"FEMALE", "MALE", "NON_BINARY", "PREFER_NOT_TO_SAY"};
        CharSequence[] labels = {"Nữ", "Nam", "Phi nhị nguyên", "Không muốn tiết lộ"};
        int checked = -1;
        for (int index = 0; index < values.length; index++) {
            if (values[index].equals(selectedGender[0])) {
                checked = index;
                break;
            }
        }
        new AlertDialog.Builder(this)
                .setTitle("Chọn giới tính")
                .setSingleChoiceItems(labels, checked, (dialog, which) -> {
                    selectedGender[0] = values[which];
                    gender.setText("Giới tính: " + genderLabel(selectedGender[0]));
                    clearGender.setEnabled(true);
                    dialog.dismiss();
                })
                .setNegativeButton("Huỷ", null)
                .show();
    }

    private void renderPendingDeviceSyncRequests(LinearLayout content) {
        LinearLayout section = Ui.column(this, 0);
        content.addView(section, Ui.matchWidthWrap());
        section.addView(profileSectionHeading("Yêu cầu đồng bộ thiết bị"),
                Ui.marginTop(this, Ui.matchWidthWrap(), 20));
        TextView loading = Ui.muted(this, "Đang kiểm tra yêu cầu…");
        loading.setPadding(Ui.dp(this, 20), Ui.dp(this, 16), Ui.dp(this, 20), Ui.dp(this, 16));
        section.addView(loading, Ui.matchWidthWrap());
        api.pendingDeviceSyncRequests(new ApiClient.Callback<>() {
            @Override
            public void onSuccess(List<Models.PendingDeviceSync> requests) {
                section.removeView(loading);
                if (requests.isEmpty()) {
                    section.addView(emptyDeviceSyncRow(), Ui.matchWidthWrap());
                    return;
                }
                boolean first = true;
                for (Models.PendingDeviceSync request : requests) {
                    if (!first) addProfileDivider(section);
                    section.addView(pendingDeviceSyncCard(request), Ui.matchWidthWrap());
                    first = false;
                }
            }

            @Override
            public void onFailure(ApiClient.ApiFailure failure) {
                section.removeView(loading);
                section.addView(Ui.muted(MainActivity.this,
                        "Danh sách thiết bị cần kết nối mạng để tải."), Ui.matchWidthWrap());
                Button reload = Ui.secondaryButton(MainActivity.this, "Tải lại danh sách");
                section.addView(reload, Ui.matchWidthWrap());
                reload.setOnClickListener(view -> refreshCurrentProfileNetworkPage());
                handleAuthFailure(failure);
            }
        });
    }

    private View emptyDeviceSyncRow() {
        LinearLayout row = Ui.row(this, 14);
        row.setBackgroundColor(getColor(R.color.surface));
        row.setPadding(Ui.dp(this, 20), Ui.dp(this, 12), Ui.dp(this, 20), Ui.dp(this, 12));
        row.setMinimumHeight(Ui.dp(this, 72));
        ImageView icon = new ImageView(this);
        icon.setImageResource(R.drawable.ic_sync);
        icon.setColorFilter(getColor(R.color.primary));
        icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        LinearLayout.LayoutParams iconParams = new LinearLayout.LayoutParams(Ui.dp(this, 24), Ui.dp(this, 24));
        iconParams.rightMargin = Ui.dp(this, 16);
        row.addView(icon, iconParams);
        LinearLayout copy = Ui.column(this, 3);
        copy.addView(Ui.titleSmall(this, "Chưa có yêu cầu mới"), Ui.matchWidthWrap());
        copy.addView(Ui.muted(this, "Không có thiết bị mới đang chờ đồng bộ."), Ui.matchWidthWrap());
        row.addView(copy, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        return row;
    }

    private void refreshCurrentProfileNetworkPage() {
        if (!networkAvailable) {
            showToast("Không có kết nối mạng.");
            return;
        }
        if (profileDestination != null) showProfileDestination(profileDestination);
    }

    private void checkPendingDeviceSyncRequests() {
        if (session == null || !networkAvailable || pendingSyncCheckInFlight
                || isFinishing() || isDestroyed()) return;
        pendingSyncCheckInFlight = true;
        api.pendingDeviceSyncRequests(new ApiClient.Callback<>() {
            @Override
            public void onSuccess(List<Models.PendingDeviceSync> requests) {
                pendingSyncCheckInFlight = false;
                if (session == null || isFinishing() || isDestroyed()) return;
                for (Models.PendingDeviceSync request : requests) {
                    if (!promptedPendingSyncDevices.add(request.deviceId)) continue;
                    new AlertDialog.Builder(MainActivity.this)
                            .setTitle("Yêu cầu đồng bộ thiết bị")
                            .setMessage("Thiết bị “" + (request.label.isBlank() ? "Thiết bị mới" : request.label)
                                    + "” muốn đăng nhập và nhận khóa để đọc lịch sử trò chuyện. Chỉ duyệt nếu bạn nhận ra thiết bị này.\n\nFingerprint:\n"
                                    + request.fingerprint)
                            .setNegativeButton("Để sau", null)
                            .setPositiveButton("Duyệt đồng bộ", (dialog, which) -> approveDeviceSync(request, false))
                            .show();
                    break;
                }
            }

            @Override
            public void onFailure(ApiClient.ApiFailure failure) {
                pendingSyncCheckInFlight = false;
            }
        });
    }

    private View pendingDeviceSyncCard(Models.PendingDeviceSync request) {
        LinearLayout card = Ui.column(this, 8);
        card.setBackgroundColor(getColor(R.color.surface));
        card.setPadding(Ui.dp(this, 20), Ui.dp(this, 16), Ui.dp(this, 20), Ui.dp(this, 16));
        card.setMinimumHeight(Ui.dp(this, 72));
        card.addView(Ui.titleSmall(this, request.label.isBlank() ? "Thiết bị mới" : request.label), Ui.matchWidthWrap());
        card.addView(Ui.muted(this, "Fingerprint: " + request.fingerprint), Ui.matchWidthWrap());
        LinearLayout actions = Ui.row(this, 8);
        Button approve = Ui.compactButton(this, "Duyệt đồng bộ");
        Button reject = Ui.textButton(this, "Từ chối");
        actions.addView(approve, Ui.wrap());
        actions.addView(reject, Ui.wrap());
        card.addView(actions, Ui.marginTop(this, Ui.matchWidthWrap(), 6));
        approve.setOnClickListener(view -> new AlertDialog.Builder(this)
                .setTitle("Cho phép đồng bộ khóa?")
                .setMessage("Chỉ tiếp tục nếu bạn nhận ra thiết bị này. Khi đồng ý, các khóa cuộc trò chuyện mà tài khoản có quyền truy cập sẽ được mã hóa cho thiết bị mới để đọc lịch sử.\n\nFingerprint:\n" + request.fingerprint)
                .setNegativeButton("Huỷ", null)
                .setPositiveButton("Đồng ý", (dialog, which) -> approveDeviceSync(request, true))
                .show());
        reject.setOnClickListener(view -> new AlertDialog.Builder(this)
                .setTitle("Từ chối thiết bị này?")
                .setMessage("Thiết bị sẽ không được đăng nhập hoặc nhận khóa cuộc trò chuyện.")
                .setNegativeButton("Huỷ", null)
                .setPositiveButton("Từ chối", (dialog, which) -> api.rejectDeviceSync(request.deviceId,
                        new ApiClient.Callback<>() {
                            @Override
                            public void onSuccess(Void ignored) {
                                showToast("Đã từ chối yêu cầu đồng bộ.");
                                if (profileDestination == ProfileDestination.DEVICES
                                        || profileDestination == ProfileDestination.DEVICE_SYNC) {
                                    showProfileDestination(profileDestination);
                                }
                            }

                            @Override
                            public void onFailure(ApiClient.ApiFailure failure) {
                                showFailureToast(failure);
                                handleAuthFailure(failure);
                            }
                        }))
                .show());
        return card;
    }

    private void approveDeviceSync(Models.PendingDeviceSync request, boolean refreshProfile) {
        if (!syncingPendingDevices.add(request.deviceId)) return;
        showToast("Đang chuyển khóa an toàn cho thiết bị mới.");
        api.conversationKeyVersions(new ApiClient.Callback<>() {
            @Override
            public void onSuccess(List<Models.ConversationKeyVersion> versions) {
                List<Models.ConversationKeyEnvelope> wrapped = new ArrayList<>();
                wrapNextConversationKeyForDevice(request, versions, 0, wrapped, refreshProfile);
            }

            @Override
            public void onFailure(ApiClient.ApiFailure failure) {
                failDeviceSync(request, failure, "Không lấy được khóa để đồng bộ thiết bị.");
            }
        });
    }

    private void wrapNextConversationKeyForDevice(Models.PendingDeviceSync request,
            List<Models.ConversationKeyVersion> versions, int index,
            List<Models.ConversationKeyEnvelope> wrapped, boolean refreshProfile) {
        if (index >= versions.size()) {
            api.approveDeviceSync(request.deviceId, wrapped, new ApiClient.Callback<>() {
                @Override
                public void onSuccess(Void ignored) {
                    syncLegacyMessageKeysForDevice(request, null, refreshProfile);
                }

                @Override
                public void onFailure(ApiClient.ApiFailure failure) {
                    failDeviceSync(request, failure, "Không lưu được khóa cho thiết bị mới.");
                }
            });
            return;
        }
        Models.ConversationKeyVersion version = versions.get(index);
        conversationKeys.keyForVersion(version.conversationId, version.membershipVersion, identity,
                new ConversationKeyManager.Callback() {
                    @Override
                    public void onSuccess(byte[] rootKey) {
                        cryptoIo.execute(() -> {
                            try {
                                List<MessageCrypto.KeyEnvelope> envelopes = MessageCrypto.createConversationKeyEnvelopes(
                                        rootKey, identity, version.conversationId, version.epochId,
                                        version.membershipVersion, List.of(request.toRecipientDevice()));
                                Models.ConversationKeyEnvelope transfer = new Models.ConversationKeyEnvelope(
                                        version.conversationId, version.membershipVersion, version.epochId,
                                        identity.deviceId(), envelopes.get(0));
                                java.util.Arrays.fill(rootKey, (byte) 0);
                                wrapped.add(transfer);
                                mainHandler.post(() -> wrapNextConversationKeyForDevice(
                                        request, versions, index + 1, wrapped, refreshProfile));
                            } catch (Exception exception) {
                                java.util.Arrays.fill(rootKey, (byte) 0);
                                mainHandler.post(() -> {
                                    syncingPendingDevices.remove(request.deviceId);
                                    showToast("Không thể chuyển khóa an toàn cho thiết bị mới.");
                                });
                            }
                        });
                    }

                    @Override
                    public void onFailure(ApiClient.ApiFailure failure) {
                        failDeviceSync(request, failure, "Không thể tải đủ khóa để đồng bộ lịch sử.");
                    }
                });
    }

    private void syncLegacyMessageKeysForDevice(Models.PendingDeviceSync request, UUID afterId,
            boolean refreshProfile) {
        api.legacyMessageKeyPage(afterId, new ApiClient.Callback<>() {
            @Override
            public void onSuccess(List<Models.LegacyMessageKey> page) {
                if (page.isEmpty()) {
                    syncLegacyAttachmentKeysForDevice(request, null, refreshProfile);
                    return;
                }
                cryptoIo.execute(() -> {
                    try {
                        MessageCrypto.RecipientDevice target = request.toRecipientDevice();
                        List<Models.WrappedLegacyKey> wrapped = new ArrayList<>(page.size());
                        for (Models.LegacyMessageKey legacy : page) {
                            MessageCrypto.KeyEnvelope envelope = MessageCrypto.rewrapLegacyMessageKey(
                                    identities, identity, legacy.conversationId, legacy.clientMessageId,
                                    legacy.senderDeviceId, legacy.membershipVersion, legacy.packetKind,
                                    legacy.sourceEnvelope, target);
                            wrapped.add(new Models.WrappedLegacyKey(legacy.messageId, envelope));
                        }
                        UUID nextAfterId = page.get(page.size() - 1).messageId;
                        mainHandler.post(() -> api.saveLegacyDeviceSyncKeys(request.deviceId, wrapped, List.of(),
                                new ApiClient.Callback<>() {
                                    @Override
                                    public void onSuccess(Void ignored) {
                                        syncLegacyMessageKeysForDevice(request, nextAfterId, refreshProfile);
                                    }

                                    @Override
                                    public void onFailure(ApiClient.ApiFailure failure) {
                                        failDeviceSync(request, failure, "Không lưu được khóa tin nhắn cũ.");
                                    }
                                }));
                    } catch (Exception exception) {
                        mainHandler.post(() -> {
                            syncingPendingDevices.remove(request.deviceId);
                            showToast("Không thể bọc lại khóa của tin nhắn cũ.");
                        });
                    }
                });
            }

            @Override
            public void onFailure(ApiClient.ApiFailure failure) {
                failDeviceSync(request, failure, "Không thể tải đủ khóa tin nhắn cũ.");
            }
        });
    }

    private void syncLegacyAttachmentKeysForDevice(Models.PendingDeviceSync request, UUID afterId,
            boolean refreshProfile) {
        api.legacyAttachmentKeyPage(afterId, new ApiClient.Callback<>() {
            @Override
            public void onSuccess(List<Models.LegacyAttachmentKey> page) {
                if (page.isEmpty()) {
                    api.completeDeviceSync(request.deviceId, new ApiClient.Callback<>() {
                        @Override
                        public void onSuccess(Void ignored) {
                            syncingPendingDevices.remove(request.deviceId);
                            showToast("Đã đồng bộ khóa lịch sử. Đăng nhập lại trên thiết bị mới để hoàn tất.");
                            if (refreshProfile && (profileDestination == ProfileDestination.DEVICES
                                    || profileDestination == ProfileDestination.DEVICE_SYNC)) {
                                showProfileDestination(profileDestination);
                            }
                        }

                        @Override
                        public void onFailure(ApiClient.ApiFailure failure) {
                            failDeviceSync(request, failure, "Chưa thể hoàn tất đồng bộ khóa.");
                        }
                    });
                    return;
                }
                cryptoIo.execute(() -> {
                    try {
                        MessageCrypto.RecipientDevice target = request.toRecipientDevice();
                        List<Models.WrappedLegacyKey> wrapped = new ArrayList<>(page.size());
                        for (Models.LegacyAttachmentKey legacy : page) {
                            MessageCrypto.KeyEnvelope envelope = MessageCrypto.rewrapLegacyFileKey(
                                    identities, identity, legacy.conversationId, legacy.attachmentId,
                                    legacy.uploaderDeviceId, legacy.membershipVersion, legacy.sourceEnvelope, target);
                            wrapped.add(new Models.WrappedLegacyKey(legacy.attachmentId, envelope));
                        }
                        UUID nextAfterId = page.get(page.size() - 1).attachmentId;
                        mainHandler.post(() -> api.saveLegacyDeviceSyncKeys(request.deviceId, List.of(), wrapped,
                                new ApiClient.Callback<>() {
                                    @Override
                                    public void onSuccess(Void ignored) {
                                        syncLegacyAttachmentKeysForDevice(request, nextAfterId, refreshProfile);
                                    }

                                    @Override
                                    public void onFailure(ApiClient.ApiFailure failure) {
                                        failDeviceSync(request, failure, "Không lưu được khóa tệp cũ.");
                                    }
                                }));
                    } catch (Exception exception) {
                        mainHandler.post(() -> {
                            syncingPendingDevices.remove(request.deviceId);
                            showToast("Không thể bọc lại khóa của tệp cũ.");
                        });
                    }
                });
            }

            @Override
            public void onFailure(ApiClient.ApiFailure failure) {
                failDeviceSync(request, failure, "Không thể tải đủ khóa tệp cũ.");
            }
        });
    }

    private void failDeviceSync(Models.PendingDeviceSync request, ApiClient.ApiFailure failure, String fallback) {
        syncingPendingDevices.remove(request.deviceId);
        showFailureToast(failure, fallback);
        handleAuthFailure(failure);
    }

    private void renderDeviceSessions(LinearLayout content, boolean showHeading) {
        LinearLayout section = Ui.column(this, 0);
        content.addView(section, showHeading
                ? Ui.marginTop(this, Ui.matchWidthWrap(), 20) : Ui.matchWidthWrap());
        if (showHeading) {
            section.addView(profileSectionHeading("Thiết bị đang đăng nhập"), Ui.matchWidthWrap());
        }
        TextView loading = Ui.muted(this, "Đang tải phiên thiết bị…");
        loading.setPadding(Ui.dp(this, 20), Ui.dp(this, 16), Ui.dp(this, 20), Ui.dp(this, 16));
        section.addView(loading, Ui.matchWidthWrap());
        api.activeDevices(new ApiClient.Callback<>() {
            @Override
            public void onSuccess(List<Models.ActiveDevice> devices) {
                section.removeView(loading);
                if (devices.isEmpty()) {
                    section.addView(emptyDeviceSessionsRow(), Ui.matchWidthWrap());
                    return;
                }
                boolean first = true;
                for (Models.ActiveDevice device : devices) {
                    if (!first) addProfileDivider(section);
                    section.addView(deviceSessionRow(device), Ui.matchWidthWrap());
                    first = false;
                }
            }

            @Override
            public void onFailure(ApiClient.ApiFailure failure) {
                section.removeView(loading);
                section.addView(Ui.muted(MainActivity.this,
                        "Danh sách thiết bị cần kết nối mạng để tải."), Ui.matchWidthWrap());
                Button reload = Ui.secondaryButton(MainActivity.this, "Tải lại danh sách");
                section.addView(reload, Ui.matchWidthWrap());
                reload.setOnClickListener(view -> refreshCurrentProfileNetworkPage());
                handleAuthFailure(failure);
            }
        });
    }

    private View emptyDeviceSessionsRow() {
        LinearLayout row = Ui.row(this, 14);
        row.setBackgroundColor(getColor(R.color.surface));
        row.setPadding(Ui.dp(this, 20), Ui.dp(this, 12), Ui.dp(this, 20), Ui.dp(this, 12));
        row.setMinimumHeight(Ui.dp(this, 72));
        ImageView icon = new ImageView(this);
        icon.setImageResource(R.drawable.ic_devices);
        icon.setColorFilter(getColor(R.color.primary));
        icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        LinearLayout.LayoutParams iconParams = new LinearLayout.LayoutParams(Ui.dp(this, 24), Ui.dp(this, 24));
        iconParams.rightMargin = Ui.dp(this, 16);
        row.addView(icon, iconParams);
        row.addView(Ui.body(this, "Chưa có thiết bị đang đăng nhập."),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        return row;
    }

    private View deviceSessionRow(Models.ActiveDevice device) {
        LinearLayout row = Ui.row(this, 14);
        row.setBackgroundColor(getColor(R.color.surface));
        android.util.TypedValue selectableBackground = new android.util.TypedValue();
        if (getTheme().resolveAttribute(android.R.attr.selectableItemBackground,
                selectableBackground, true)) {
            row.setForeground(getDrawable(selectableBackground.resourceId));
        }
        row.setPadding(Ui.dp(this, 20), Ui.dp(this, 12), Ui.dp(this, 20), Ui.dp(this, 12));
        row.setMinimumHeight(Ui.dp(this, 72));
        row.setClickable(true);
        row.setFocusable(true);

        String label = device.label.isBlank() ? "Thiết bị không tên" : device.label;
        ImageView icon = new ImageView(this);
        icon.setImageResource(R.drawable.ic_devices);
        icon.setColorFilter(getColor(R.color.primary));
        icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        LinearLayout.LayoutParams iconParams = new LinearLayout.LayoutParams(Ui.dp(this, 28), Ui.dp(this, 28));
        iconParams.rightMargin = Ui.dp(this, 16);
        row.addView(icon, iconParams);
        LinearLayout copy = Ui.column(this, 3);
        TextView name = Ui.titleSmall(this, label);
        name.setTextSize(16);
        name.setMaxLines(1);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        copy.addView(name, Ui.matchWidthWrap());
        TextView location = Ui.muted(this, deviceLocationLabel(device));
        location.setMaxLines(1);
        location.setEllipsize(android.text.TextUtils.TruncateAt.END);
        copy.addView(location, Ui.matchWidthWrap());
        row.addView(copy, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        TextView chevron = Ui.body(this, "›");
        chevron.setTextSize(24);
        chevron.setTextColor(getColor(R.color.muted_ink));
        chevron.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        LinearLayout.LayoutParams chevronParams = new LinearLayout.LayoutParams(
                Ui.dp(this, 20), ViewGroup.LayoutParams.WRAP_CONTENT);
        chevronParams.leftMargin = Ui.dp(this, 8);
        row.addView(chevron, chevronParams);
        row.setContentDescription(label + ", " + deviceLocationLabel(device));
        row.setOnClickListener(view -> showDeviceDetails(device));
        return row;
    }

    private String deviceLocationLabel(Models.ActiveDevice device) {
        String city = device.city == null ? "" : device.city.trim();
        String country = device.country == null ? "" : device.country.trim();
        if (!city.isBlank() && !country.isBlank()) return city + ", " + country;
        if (!city.isBlank()) return city;
        if (!country.isBlank()) return country;
        return "Chưa rõ vị trí";
    }

    private void showDeviceDetails(Models.ActiveDevice device) {
        Dialog sheetDialog = new Dialog(this);
        sheetDialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout sheet = Ui.column(this, 0);
        GradientDrawable background = new GradientDrawable();
        background.setColor(getColor(R.color.surface));
        float corner = Ui.dp(this, 24);
        background.setCornerRadii(new float[] {corner, corner, corner, corner, 0, 0, 0, 0});
        sheet.setBackground(background);
        sheet.setPadding(0, Ui.dp(this, 12), 0, Ui.dp(this, 8));

        View handle = new View(this);
        handle.setBackgroundColor(getColor(R.color.outline));
        LinearLayout.LayoutParams handleParams = new LinearLayout.LayoutParams(Ui.dp(this, 44), Ui.dp(this, 4));
        handleParams.gravity = Gravity.CENTER_HORIZONTAL;
        sheet.addView(handle, handleParams);

        FrameLayout iconHolder = new FrameLayout(this);
        GradientDrawable iconBackground = new GradientDrawable();
        iconBackground.setColor(getColor(R.color.canvas));
        iconBackground.setCornerRadius(Ui.dp(this, 4));
        iconHolder.setBackground(iconBackground);
        ImageView icon = new ImageView(this);
        icon.setImageResource(R.drawable.ic_devices);
        icon.setColorFilter(getColor(R.color.primary));
        iconHolder.addView(icon, new FrameLayout.LayoutParams(
                Ui.dp(this, 32), Ui.dp(this, 32), Gravity.CENTER));
        LinearLayout.LayoutParams iconHolderParams = new LinearLayout.LayoutParams(
                Ui.dp(this, 60), Ui.dp(this, 60));
        iconHolderParams.gravity = Gravity.CENTER_HORIZONTAL;
        iconHolderParams.topMargin = Ui.dp(this, 20);
        sheet.addView(iconHolder, iconHolderParams);

        String label = device.label.isBlank() ? "Thiết bị không tên" : device.label;
        TextView title = Ui.titleSmall(this, label);
        title.setGravity(Gravity.CENTER);
        title.setMaxLines(2);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        title.setPadding(Ui.dp(this, 24), 0, Ui.dp(this, 24), 0);
        sheet.addView(title, Ui.marginTop(this, Ui.matchWidthWrap(), 12));
        TextView currentStatus = Ui.muted(this, device.currentDevice ? "Thiết bị này" : "Đang đăng nhập");
        currentStatus.setGravity(Gravity.CENTER);
        sheet.addView(currentStatus, Ui.marginTop(this, Ui.matchWidthWrap(), 3));

        addDeviceDetailRow(sheet, "Đăng nhập lần đầu", formatDeviceTime(device.firstLoggedInAt));
        addProfileDivider(sheet);
        addDeviceDetailRow(sheet, "Hoạt động gần nhất", formatDeviceTime(device.lastActiveAt));
        addProfileDivider(sheet);
        addDeviceDetailRow(sheet, "Vị trí ước lượng", deviceLocationLabel(device));
        addProfileDivider(sheet);
        addDeviceDetailRow(sheet, "Phiên còn hiệu lực", Integer.toString(device.activeSessionCount));
        addProfileDivider(sheet);

        LinearLayout logout = Ui.row(this, 16);
        logout.setPadding(Ui.dp(this, 20), Ui.dp(this, 12), Ui.dp(this, 20), Ui.dp(this, 12));
        logout.setMinimumHeight(Ui.dp(this, 68));
        logout.setClickable(true);
        logout.setFocusable(true);
        logout.setBackgroundColor(getColor(R.color.surface));
        ImageView logoutIcon = new ImageView(this);
        logoutIcon.setImageResource(R.drawable.ic_logout_device);
        logoutIcon.setColorFilter(getColor(R.color.danger));
        logoutIcon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        LinearLayout.LayoutParams logoutIconParams = new LinearLayout.LayoutParams(
                Ui.dp(this, 24), Ui.dp(this, 24));
        logoutIconParams.rightMargin = Ui.dp(this, 16);
        logout.addView(logoutIcon, logoutIconParams);
        TextView logoutLabel = Ui.body(this,
                device.currentDevice ? "Đăng xuất khỏi thiết bị này" : "Đăng xuất thiết bị này");
        logoutLabel.setTextColor(getColor(R.color.danger));
        logout.addView(logoutLabel, Ui.matchWidthWrap());
        logout.setOnClickListener(view -> logoutDevice(device, sheetDialog));
        sheet.addView(logout, Ui.matchWidthWrap());

        sheetDialog.setContentView(sheet);
        sheetDialog.setCanceledOnTouchOutside(true);
        Window window = sheetDialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            window.setDimAmount(0.42f);
            window.setGravity(Gravity.BOTTOM);
            window.setWindowAnimations(R.style.AvatarBottomSheetAnimation);
            window.setNavigationBarColor(getColor(R.color.surface));
            window.getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        }
        sheetDialog.show();
        if (window != null) {
            window.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT);
        }
    }

    private void addDeviceDetailRow(LinearLayout sheet, String label, String value) {
        LinearLayout row = Ui.row(this, 12);
        row.setPadding(Ui.dp(this, 20), Ui.dp(this, 12), Ui.dp(this, 20), Ui.dp(this, 12));
        row.setMinimumHeight(Ui.dp(this, 52));
        TextView labelView = Ui.muted(this, label);
        row.addView(labelView, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.9f));
        TextView valueView = Ui.body(this, value);
        valueView.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        valueView.setMaxLines(2);
        valueView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        row.addView(valueView, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.1f));
        sheet.addView(row, Ui.matchWidthWrap());
    }

    private void logoutDevice(Models.ActiveDevice device, Dialog sheetDialog) {
        sheetDialog.dismiss();
        if (device.currentDevice) {
            if (!networkAvailable) {
                showToast("Đã đăng xuất khỏi thiết bị.");
                clearLocalSession();
                return;
            }
            api.logout(new ApiClient.Callback<>() {
                @Override
                public void onSuccess(Void ignored) {
                    showToast("Đã đăng xuất khỏi thiết bị.");
                    clearLocalSession();
                }

                @Override
                public void onFailure(ApiClient.ApiFailure failure) {
                    if ("NO_NETWORK".equals(failure.code())
                            || "NETWORK_OR_PROTOCOL_ERROR".equals(failure.code())) {
                        showToast("Đã đăng xuất khỏi thiết bị.");
                    } else {
                        showToast("Đã đăng xuất tại đây; phiên trên máy chủ có thể vẫn còn hiệu lực.");
                    }
                    clearLocalSession();
                }
            });
            return;
        }
        api.logoutOtherDevice(device.deviceId, new ApiClient.Callback<>() {
            @Override
            public void onSuccess(Void ignored) {
                showToast("Đăng xuất khỏi thiết bị thành công");
                if (profileDestination == ProfileDestination.DEVICES
                        || profileDestination == ProfileDestination.DEVICE_SESSIONS) {
                    showProfileDestination(profileDestination);
                }
            }

            @Override
            public void onFailure(ApiClient.ApiFailure failure) {
                showFailureToast(failure);
                handleAuthFailure(failure);
            }
        });
    }

    private static LocalDate parseProfileDate(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(value);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String profileBirthDateLabel(String value) {
        LocalDate parsed = parseProfileDate(value);
        return parsed == null ? "Chưa cập nhật" : PROFILE_DATE_FORMAT.format(parsed);
    }

    private static String birthDateButtonLabel(LocalDate value) {
        return value == null ? "" : PROFILE_DATE_FORMAT.format(value);
    }

    private static String genderLabel(String value) {
        if ("FEMALE".equals(value)) {
            return "Nữ";
        }
        if ("MALE".equals(value)) {
            return "Nam";
        }
        if ("NON_BINARY".equals(value)) {
            return "Phi nhị nguyên";
        }
        if ("PREFER_NOT_TO_SAY".equals(value)) {
            return "Không muốn tiết lộ";
        }
        return "Chưa chọn";
    }

    private static String formatDeviceTime(Instant value) {
        if (value == null) {
            return "không rõ";
        }
        return DEVICE_TIME_FORMAT.format(value.atZone(ZoneId.systemDefault()));
    }

    private void showConversation(Models.Conversation conversation) {
        removeHomeDataObservers();
        removeGlobalSearchCacheObservers();
        removeConversationMessagesObserver();
        ScreenSwap swap = beginScreenSwap("conversation:" + conversation.id, ScreenDirection.FORWARD);
        userSearchRequestGeneration++;
        if (pendingUserSearch != null) {
            mainHandler.removeCallbacks(pendingUserSearch);
            pendingUserSearch = null;
        }
        globalSearchField = null;
        profileDestination = null;
        selectedConversation = conversation;
        conversationHistoryContextMode = false;
        conversationHistoryHasMore = true;
        conversationOlderAttemptedBefore = 0;
        pendingConversationHighlightSequence = 0;
        lastMessageSequence = 0;
        lastRenderedFirstSequence = 0;
        lastRenderedLastSequence = 0;
        lastRenderedPendingCount = 0;
        conversationSearchGeneration++;
        conversationSearchActive = false;
        conversationSearchHistoryLoading = false;
        conversationSearchHistoryLoaded = false;
        conversationSearchQuery = "";
        conversationMessages.clear();
        conversationSearchMessages.clear();
        conversationTimelineRows.clear();
        chatSenderUsersByDevice.clear();
        if (identity != null && session != null) chatSenderUsersByDevice.put(identity.deviceId(), session.userId());
        LinearLayout shell = Ui.column(this, 0);
        shell.setBackgroundColor(getColor(R.color.canvas));

        LinearLayout header = Ui.row(this, 0);
        header.setBackgroundResource(R.drawable.bg_chat_toolbar);
        header.setPadding(Ui.dp(this, 8), Ui.dp(this, 4), Ui.dp(this, 8), Ui.dp(this, 4));
        ImageButton back = new ImageButton(this);
        back.setImageResource(R.drawable.ic_arrow_back);
        back.setColorFilter(Color.WHITE);
        back.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        back.setBackgroundColor(Color.TRANSPARENT);
        back.setContentDescription("Quay lại danh sách đoạn chat");
        header.addView(back, new LinearLayout.LayoutParams(Ui.dp(this, 44), Ui.dp(this, 48)));
        conversationTitle = Ui.titleSmall(this, conversationRowTitle(conversation));
        conversationTitle.setTextColor(Color.WHITE);
        conversationTitle.setGravity(Gravity.CENTER_VERTICAL);
        conversationTitle.setIncludeFontPadding(false);
        conversationTitle.setMaxLines(1);
        conversationTitle.setEllipsize(android.text.TextUtils.TruncateAt.END);
        header.addView(conversationTitle, new LinearLayout.LayoutParams(0, Ui.dp(this, 48), 1));
        conversationSearchField = new EditText(this);
        conversationSearchField.setHint("Tìm tin nhắn");
        conversationSearchField.setSingleLine(true);
        conversationSearchField.setTextSize(16);
        conversationSearchField.setTextColor(Color.WHITE);
        conversationSearchField.setHintTextColor(getColor(R.color.chat_toolbar_hint));
        conversationSearchField.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_FILTER);
        conversationSearchField.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        conversationSearchField.setFilters(new InputFilter[] {new InputFilter.LengthFilter(254)});
        android.graphics.drawable.TransitionDrawable conversationSearchBackground =
                new android.graphics.drawable.TransitionDrawable(new android.graphics.drawable.Drawable[] {
                        new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT),
                        getDrawable(R.drawable.bg_input).mutate()
                });
        conversationSearchBackground.setCrossFadeEnabled(true);
        conversationSearchBackground.resetTransition();
        conversationSearchField.setBackground(conversationSearchBackground);
        conversationSearchField.setBackgroundTintList(null);
        conversationSearchField.setPadding(Ui.dp(this, 4), 0, Ui.dp(this, 4), 0);
        android.graphics.drawable.Drawable fieldSearchIcon = getDrawable(R.drawable.ic_search).mutate();
        fieldSearchIcon.setTint(Color.WHITE);
        int fieldSearchIconSize = Ui.dp(this, 20);
        fieldSearchIcon.setBounds(0, 0, fieldSearchIconSize, fieldSearchIconSize);
        conversationSearchField.setCompoundDrawables(fieldSearchIcon, null, null, null);
        conversationSearchField.setCompoundDrawablePadding(Ui.dp(this, 8));
        int[] conversationSearchIconColor = {Color.WHITE};
        android.animation.ValueAnimator[] conversationSearchStyleAnimator = {null};
        conversationSearchField.setOnFocusChangeListener((view, hasFocus) ->
                animateGlobalSearchAppearance(conversationSearchField, fieldSearchIcon,
                        conversationSearchBackground, conversationSearchIconColor,
                        conversationSearchStyleAnimator, hasFocus));
        conversationSearchField.setVisibility(View.GONE);
        conversationSearchField.setContentDescription("Tìm nội dung tin nhắn trong cuộc trò chuyện này");
        header.addView(conversationSearchField, new LinearLayout.LayoutParams(0, Ui.dp(this, 48), 1));
        conversationSearchButton = new ImageButton(this);
        conversationSearchButton.setImageResource(R.drawable.ic_search);
        conversationSearchButton.setColorFilter(Color.WHITE);
        conversationSearchButton.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        conversationSearchButton.setBackgroundColor(Color.TRANSPARENT);
        conversationSearchButton.setPadding(Ui.dp(this, 12), Ui.dp(this, 12), Ui.dp(this, 12), Ui.dp(this, 12));
        conversationSearchButton.setContentDescription("Tìm tin nhắn trong cuộc trò chuyện");
        header.addView(conversationSearchButton, new LinearLayout.LayoutParams(Ui.dp(this, 44), Ui.dp(this, 48)));
        shell.addView(header, Ui.matchWidthWrap());

        chatStatus = Ui.status(this, "");
        chatStatus.setVisibility(View.GONE);
        chatStatus.setPadding(Ui.dp(this, 16), 0, Ui.dp(this, 16), Ui.dp(this, 4));
        if (!networkAvailable) {
            setChatStatus("○ Mất mạng · đang dùng tin nhắn đã lưu trên thiết bị");
        }
        shell.addView(chatStatus, Ui.matchWidthWrap());

        conversationTimelineView = new ListView(this);
        hideScrollbars(conversationTimelineView);
        conversationTimelineView.setDivider(null);
        conversationTimelineView.setSelector(android.R.color.transparent);
        conversationTimelineView.setCacheColorHint(Color.TRANSPARENT);
        conversationTimelineView.setBackgroundColor(getColor(R.color.canvas));
        conversationTimelineView.setPadding(Ui.dp(this, 12), Ui.dp(this, 8),
                Ui.dp(this, 12), Ui.dp(this, 12));
        conversationTimelineView.setClipToPadding(false);
        conversationTimelineAdapter = new ConversationTimelineAdapter();
        conversationTimelineView.setAdapter(conversationTimelineAdapter);
        conversationTimelineView.setOnScrollListener(new android.widget.AbsListView.OnScrollListener() {
            private int previousFirstVisible;

            @Override public void onScrollStateChanged(android.widget.AbsListView view, int scrollState) { }

            @Override public void onScroll(android.widget.AbsListView view, int firstVisibleItem,
                    int visibleItemCount, int totalItemCount) {
                if (firstVisibleItem < previousFirstVisible && firstVisibleItem <= 2
                        && !conversationOlderPageLoading && conversationHistoryHasMore
                        && selectedConversation != null && !conversationSearchActive) {
                    loadOlderConversationMessages(selectedConversation);
                }
                previousFirstVisible = firstVisibleItem;
            }
        });

        conversationSearchScroll = new ScrollView(this);
        hideScrollbars(conversationSearchScroll);
        conversationSearchScroll.setFillViewport(true);
        conversationSearchScroll.setClipToPadding(false);
        conversationSearchScroll.setVisibility(View.GONE);
        messageColumn = Ui.column(this, 8);
        messageColumn.setPadding(Ui.dp(this, 12), Ui.dp(this, 12), Ui.dp(this, 12), Ui.dp(this, 12));
        conversationSearchScroll.addView(messageColumn, Ui.matchWidthWrap());
        FrameLayout historyContainer = new FrameLayout(this);
        historyContainer.addView(conversationTimelineView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        historyContainer.addView(conversationSearchScroll, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        shell.addView(historyContainer,
                new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        LinearLayout composer = Ui.row(this, 4);
        composer.setBackgroundColor(getColor(R.color.surface));
        composer.setPadding(Ui.dp(this, 8), Ui.dp(this, 8), Ui.dp(this, 8), Ui.dp(this, 8));
        ImageButton attach = composerIconButton(R.drawable.ic_attach, "Đính kèm tệp, ảnh hoặc chụp ảnh");
        ImageButton image = composerIconButton(R.drawable.ic_composer_image, "Chọn ảnh từ thiết bị");
        EditText text = Ui.input(this, "Nhập tin nhắn...",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        text.setBackgroundColor(Color.TRANSPARENT);
        text.setPadding(Ui.dp(this, 12), Ui.dp(this, 8), Ui.dp(this, 12), Ui.dp(this, 8));
        text.setMaxLines(4);
        text.setMinHeight(Ui.dp(this, 44));
        text.setImeOptions(EditorInfo.IME_ACTION_SEND | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        text.setContentDescription("Nhập tin nhắn đã mã hóa");
        ImageButton send = composerIconButton(R.drawable.ic_send, "Gửi tin nhắn");
        send.setEnabled(false);
        attach.setEnabled(false);
        image.setEnabled(false);
        composer.addView(attach, new LinearLayout.LayoutParams(Ui.dp(this, 44), Ui.dp(this, 44)));
        composer.addView(image, new LinearLayout.LayoutParams(Ui.dp(this, 44), Ui.dp(this, 44)));
        composer.addView(text, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        composer.addView(send, new LinearLayout.LayoutParams(Ui.dp(this, 44), Ui.dp(this, 44)));
        conversationComposer = composer;
        shell.addView(composer, Ui.matchWidthWrap());
        root.addView(shell, Ui.match());
        finishScreenSwap(swap);
        observeConversationMessages(conversation);
        observeConversationOutbox(conversation);
        loadMessages(conversation, false);

        back.setOnClickListener(view -> {
            if (conversationSearchActive) closeConversationSearch();
            else showHome(Tab.CHATS, ScreenDirection.BACK);
        });
        conversationSearchButton.setOnClickListener(view -> {
            if (conversationSearchActive) {
                closeConversationSearch();
            } else {
                openConversationSearch();
            }
        });
        conversationSearchField.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence value, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence value, int start, int before, int count) {
                scheduleConversationHistorySearch(value == null ? "" : value.toString());
            }
            @Override public void afterTextChanged(Editable value) { }
        });
        conversationSearchField.setOnEditorActionListener((view, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                hideSoftKeyboard(conversationSearchField);
                startConversationHistorySearchNow();
                return true;
            }
            return false;
        });
        send.setOnClickListener(view -> {
            Models.Conversation active = selectedConversation;
            if (active != null && active.id.equals(conversation.id)) sendTextMessage(active, text, send);
        });
        text.setOnEditorActionListener((view, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                Models.Conversation active = selectedConversation;
                if (active != null && active.id.equals(conversation.id)) sendTextMessage(active, text, send);
                return true;
            }
            return false;
        });
        attach.setOnClickListener(view -> showChatAttachmentChoices());
        image.setOnClickListener(view -> openDocument("image/*", PICK_IMAGE));
        setChatStatus("Hiển thị tin nhắn đã lưu trên thiết bị…");
        if ("GROUP".equals(conversation.type)) {
            api.recipientDevices(conversation.id, new ApiClient.Callback<>() {
                @Override
                public void onSuccess(List<Models.RemoteDevice> devices) {
                    runOnUiThread(() -> {
                        if (selectedConversation != null && selectedConversation.id.equals(conversation.id)) {
                            for (Models.RemoteDevice device : devices) {
                                if (device.userId != null) chatSenderUsersByDevice.put(device.deviceId, device.userId);
                            }
                            if (conversationSearchActive) renderConversationSearchResults(false);
                            else if (!conversationMessages.isEmpty()) renderConversationTimeline();
                        }
                    });
                }

                @Override
                public void onFailure(ApiClient.ApiFailure failure) {
                    handleAuthFailure(failure);
                }
            });
        }
        conversationKeys.ensureCurrent(conversation, identity, new ConversationKeyManager.Callback() {
            @Override
            public void onSuccess(byte[] rootKey) {
                java.util.Arrays.fill(rootKey, (byte) 0);
                refreshConversationReadiness(conversation, send, attach, image);
            }

            @Override
            public void onFailure(ApiClient.ApiFailure failure) {
                runOnUiThread(() -> {
                    if (selectedConversation != null && selectedConversation.id.equals(conversation.id)) {
                        if ("NO_NETWORK".equals(failure.code())) {
                            send.setEnabled(true);
                            attach.setEnabled(true);
                            image.setEnabled(true);
                            setChatStatus("○ Mất mạng · tin nhắn có khóa đã lưu có thể chờ gửi");
                        } else {
                            setChatStatus("Chưa sẵn sàng: cần hoàn tất thiết lập khóa trên các thiết bị thành viên.");
                        }
                    }
                    handleAuthFailure(failure);
                });
            }
        });
    }

    private Button toolbarTextButton(String label) {
        Button button = Ui.compactButton(this, label);
        button.setAllCaps(false);
        button.setTextColor(Color.WHITE);
        button.setBackgroundColor(Color.TRANSPARENT);
        button.setPadding(Ui.dp(this, 4), 0, Ui.dp(this, 4), 0);
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        return button;
    }

    private ImageButton composerIconButton(int drawable, String description) {
        ImageButton button = new ImageButton(this);
        button.setImageResource(drawable);
        button.setColorFilter(getColor(R.color.primary));
        button.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        button.setBackgroundColor(Color.TRANSPARENT);
        button.setPadding(Ui.dp(this, 8), Ui.dp(this, 8), Ui.dp(this, 8), Ui.dp(this, 8));
        button.setContentDescription(description);
        return button;
    }

    private void showChatAttachmentChoices() {
        new AlertDialog.Builder(this)
                .setItems(new CharSequence[] {"Chọn tệp", "Chọn ảnh", "Chụp ảnh"}, (dialog, which) -> {
                    if (which == 0) openDocument("*/*", PICK_FILE);
                    else if (which == 1) openDocument("image/*", PICK_IMAGE);
                    else requestCamera();
                })
                .show();
    }

    private void refreshConversationReadiness(Models.Conversation conversation, View send,
            View attach, View image) {
        if (selectedConversation == null || !selectedConversation.id.equals(conversation.id)) return;
        if (!networkAvailable) {
            send.setEnabled(true);
            attach.setEnabled(true);
            image.setEnabled(true);
            setChatStatus("○ Mất mạng · đang dùng khóa và lịch sử đã lưu trên thiết bị");
            return;
        }
        api.conversations(new ApiClient.Callback<>() {
            @Override
            public void onSuccess(List<Models.Conversation> conversations) {
                Models.Conversation latest = null;
                for (Models.Conversation item : conversations) {
                    if (item.id.equals(conversation.id)) {
                        latest = item;
                        break;
                    }
                }
                if (latest != null && latest.keyReady) {
                    runOnUiThread(() -> {
                        if (selectedConversation == null || !selectedConversation.id.equals(conversation.id)) return;
                        send.setEnabled(true);
                        attach.setEnabled(true);
                        image.setEnabled(true);
                        setChatStatus(realtimeConnected ? "● realtime · khóa đã sẵn sàng" : "○ REST · khóa đã sẵn sàng");
                    });
                } else {
                    runOnUiThread(() -> {
                        if (selectedConversation != null && selectedConversation.id.equals(conversation.id)) {
                            setChatStatus("Đang chờ thiết bị thành viên lưu khóa mã hóa…");
                            mainHandler.postDelayed(() -> refreshConversationReadiness(
                                    conversation, send, attach, image), 4000);
                        }
                    });
                }
            }

            @Override
            public void onFailure(ApiClient.ApiFailure failure) {
                runOnUiThread(() -> {
                    if (selectedConversation != null && selectedConversation.id.equals(conversation.id)) {
                        setChatStatus("Chưa kiểm tra được trạng thái khóa. Đang thử lại…");
                        mainHandler.postDelayed(() -> refreshConversationReadiness(
                                conversation, send, attach, image), 5000);
                    }
                    handleAuthFailure(failure);
                });
            }
        });
    }

    private void sendTextMessage(Models.Conversation conversation, EditText text, View send) {
        String plaintext = text.getText().toString().trim();
        if (plaintext.isEmpty()) {
            return;
        }
        String sendingAccountId = currentAccountId();
        Session sendingSession = session;
        DeviceIdentityManager.DeviceIdentity sendingIdentity = identity;
        if (sendingAccountId == null || sendingSession == null || sendingIdentity == null) {
            showToast("Vui lòng đăng nhập lại để gửi tin nhắn.");
            return;
        }
        UUID sendingUserId = sendingSession.userId();
        UUID sendingDeviceId = sendingIdentity.deviceId();
        send.setEnabled(false);
        setChatStatus("Đang mã hóa bằng khóa cuộc trò chuyện…");
        if (!networkAvailable) {
            cryptoIo.execute(() -> {
                byte[] key = null;
                try {
                    key = conversationKeys.loadAcknowledgedKeyForOffline(
                            conversation.id, conversation.membershipVersion);
                    if (key == null) {
                        runOnUiThread(() -> {
                            send.setEnabled(true);
                            setChatStatus("○ Mất mạng · cần tải khóa trước khi gửi tin nhắn");
                            showToast("Không có kết nối mạng.");
                        });
                        return;
                    }
                    enqueueEncryptedTextMessage(conversation, text, send, plaintext, key, true,
                            sendingAccountId, sendingUserId, sendingDeviceId);
                } catch (Exception exception) {
                    runOnUiThread(() -> {
                        send.setEnabled(true);
                        setChatStatus("○ Mất mạng · chưa thể tạo tin nhắn chờ gửi");
                        showToast("Không có kết nối mạng.");
                    });
                }
            });
            return;
        }
        conversationKeys.ensureCurrent(conversation, sendingIdentity, new ConversationKeyManager.Callback() {
            @Override
            public void onSuccess(byte[] conversationKey) {
                enqueueEncryptedTextMessage(conversation, text, send, plaintext, conversationKey, false,
                        sendingAccountId, sendingUserId, sendingDeviceId);
            }

            @Override
            public void onFailure(ApiClient.ApiFailure failure) {
                send.setEnabled(true);
                setChatStatus("");
                showFailureToast(failure);
                handleAuthFailure(failure);
            }
        });
    }

    private void enqueueEncryptedTextMessage(Models.Conversation conversation, EditText text, View send,
            String plaintext, byte[] conversationKey, boolean queuedOffline, String accountId,
            UUID senderUserId, UUID senderDeviceId) {
        cryptoIo.execute(() -> {
            try {
                MessageCrypto.EncryptedPacket packet = MessageCrypto.encryptConversationPayload(
                        senderDeviceId, conversation.id, conversation.membershipVersion,
                        "TEXT", plaintext, conversationKey);
                java.util.Arrays.fill(conversationKey, (byte) 0);
                chatRepository.enqueueTextMessage(accountId, conversation.id, senderDeviceId,
                        senderUserId, packet, new ChatRepository.Callback<>() {
                            @Override public void onSuccess(Void ignored) {
                                text.setText("");
                                send.setEnabled(true);
                                if (selectedConversation != null
                                        && selectedConversation.id.equals(conversation.id)) {
                                    setChatStatus(queuedOffline
                                            ? "○ Mất mạng · tin nhắn đang chờ gửi"
                                            : "Đang gửi tin nhắn…");
                                }
                                if (queuedOffline) {
                                    showToast("Tin nhắn sẽ gửi khi có mạng.");
                                } else {
                                    chatRepository.flushOutbox(accountId, new ChatRepository.Callback<>() {
                                        @Override public void onSuccess(Void sent) {
                                            if (selectedConversation != null
                                                    && selectedConversation.id.equals(conversation.id)) {
                                                setChatStatus(realtimeConnected
                                                        ? "● realtime · đã gửi tin nhắn"
                                                        : "Đã gửi tin nhắn");
                                                showToast("Đã gửi tin nhắn.");
                                            }
                                        }

                                        @Override public void onFailure(Exception failure) {
                                            if (failure instanceof ApiClient.ApiFailure apiFailure) {
                                                handleAuthFailure(apiFailure);
                                                if ("NO_NETWORK".equals(apiFailure.code())
                                                        || "NETWORK_OR_PROTOCOL_ERROR".equals(apiFailure.code())) {
                                                    showToast("Tin nhắn sẽ gửi khi có mạng.");
                                                } else if ("OUTBOX_RETRY_DEFERRED".equals(apiFailure.code())) {
                                                    showToast("Tin nhắn đang chờ thử lại.");
                                                } else if ("OUTBOX_RETRY_LIMIT_REACHED".equals(apiFailure.code())) {
                                                    showToast("Tin nhắn tạm dừng sau nhiều lần thử. Chạm tin để gửi lại.");
                                                } else showFailureToast(apiFailure);
                                            } else showToast("Tin nhắn đang chờ gửi lại.");
                                        }
                                    });
                                }
                            }

                            @Override public void onFailure(Exception failure) {
                                send.setEnabled(true);
                                setChatStatus("");
                                showToast("Không thể lưu tin nhắn để gửi.");
                            }
                        });
            } catch (Exception exception) {
                java.util.Arrays.fill(conversationKey, (byte) 0);
                runOnUiThread(() -> {
                    send.setEnabled(true);
                    setChatStatus("");
                    showToast("Không thể mã hóa tin nhắn. Hãy thử lại.");
                });
            }
        });
    }

    private void openConversationSearch() {
        if (selectedConversation == null) return;
        conversationSearchActive = true;
        conversationSearchButton.setContentDescription("Đóng tìm kiếm tin nhắn");
        conversationComposer.setVisibility(View.GONE);
        conversationTitle.setVisibility(View.GONE);
        conversationSearchField.setVisibility(View.VISIBLE);
        conversationTimelineView.setVisibility(View.GONE);
        conversationSearchScroll.setVisibility(View.VISIBLE);
        conversationSearchField.setText("");
        conversationSearchField.requestFocus();
        renderConversationSearchResults(true);
        conversationSearchField.post(() -> Ui.requestSoftKeyboard(this, conversationSearchField));
    }

    private void closeConversationSearch() {
        if (!conversationSearchActive) return;
        cancelConversationHistorySearch();
        conversationSearchGeneration++;
        hideSoftKeyboard(conversationSearchField);
        conversationSearchField.clearFocus();
        conversationSearchActive = false;
        conversationSearchButton.setContentDescription("Tìm tin nhắn trong cuộc trò chuyện");
        conversationComposer.setVisibility(View.VISIBLE);
        conversationSearchQuery = "";
        conversationSearchField.setText("");
        conversationSearchField.setVisibility(View.GONE);
        conversationTitle.setVisibility(View.VISIBLE);
        conversationSearchButton.setVisibility(View.VISIBLE);
        conversationSearchScroll.setVisibility(View.GONE);
        conversationTimelineView.setVisibility(View.VISIBLE);
        conversationSearchMessages.clear();
        conversationSearchHistoryLoading = false;
        conversationSearchHistoryLoaded = false;
        conversationSearchHistoryPartial = false;
        renderConversationTimeline();
    }

    private void scheduleConversationHistorySearch(String query) {
        conversationSearchQuery = query;
        cancelConversationHistorySearch();
        int generation = ++conversationSearchGeneration;
        conversationSearchMessages.clear();
        conversationSearchPageIndex = 0;
        conversationSearchScannedMessages = 0;
        conversationSearchUnreadableMessages = 0;
        conversationSearchHistoryLoading = false;
        conversationSearchHistoryLoaded = false;
        conversationSearchHistoryPartial = false;
        renderConversationSearchResults(true);
        if (!conversationSearchActive || query == null || query.trim().isEmpty()) return;
        Models.Conversation conversation = selectedConversation;
        if (conversation == null) return;
        pendingConversationSearch = () -> startConversationHistorySearch(conversation, generation, query);
        mainHandler.postDelayed(pendingConversationSearch, 300L);
    }

    private void startConversationHistorySearchNow() {
        if (pendingConversationSearch == null) return;
        mainHandler.removeCallbacks(pendingConversationSearch);
        Runnable start = pendingConversationSearch;
        pendingConversationSearch = null;
        start.run();
    }

    private void startConversationHistorySearch(
            Models.Conversation conversation, int generation, String query) {
        pendingConversationSearch = null;
        String accountId = currentAccountId();
        if (accountId == null || !isCurrentConversationSearch(conversation, generation)) return;
        conversationSearchHistoryLoading = true;
        renderConversationSearchResults(true);
        ConversationHistorySearch.Source source = new ConversationHistorySearch.Source() {
            @Override public boolean remoteAvailable() {
                return networkAvailable;
            }

            @Override public void cachedBefore(long beforeSequence, ChatRepository.Callback<ChatRepository.HistoryPage> callback) {
                chatRepository.readCachedMessagesBefore(accountId, conversation.id, beforeSequence,
                        ChatRepository.HISTORY_PAGE_SIZE, callback);
            }

            @Override public void latest(ChatRepository.Callback<ChatRepository.HistoryPage> callback) {
                chatRepository.loadLatestMessages(accountId, conversation.id, new ChatRepository.Callback<>() {
                    @Override public void onSuccess(ChatRepository.HistoryPage page) {
                        callback.onSuccess(page);
                    }

                    @Override public void onFailure(Exception failure) {
                        handleConversationAccessFailure(failure);
                        callback.onFailure(failure);
                    }
                });
            }

            @Override public void before(long beforeSequence, ChatRepository.Callback<ChatRepository.HistoryPage> callback) {
                chatRepository.loadOlderMessages(accountId, conversation.id, beforeSequence,
                        new ChatRepository.Callback<>() {
                            @Override public void onSuccess(ChatRepository.HistoryPage page) {
                                if (page != null) handleConversationAccessFailure(page.refreshFailure);
                                callback.onSuccess(page);
                            }

                            @Override public void onFailure(Exception failure) {
                                handleConversationAccessFailure(failure);
                                callback.onFailure(failure);
                            }
                        });
            }
        };
        ConversationHistorySearch.Processor processor = (page, normalizedQuery, callback) ->
                processConversationSearchPage(conversation, generation, page, normalizedQuery, callback);
        conversationHistorySearch = new ConversationHistorySearch(query, source, processor, update ->
                runOnUiThread(() -> {
                    if (!isCurrentConversationSearch(conversation, generation)) return;
                    conversationSearchMessages.clear();
                    conversationSearchMessages.addAll(update.matches);
                    conversationSearchScannedMessages = update.scannedMessages;
                    conversationSearchUnreadableMessages = update.unreadableMessages;
                    conversationSearchHistoryLoading = update.loading;
                    conversationSearchHistoryLoaded = update.complete;
                    conversationSearchHistoryPartial = update.partial;
                    renderConversationSearchResults(false);
                }));
        conversationHistorySearch.start();
    }

    private void processConversationSearchPage(Models.Conversation conversation, int generation,
            List<Models.WireMessage> page, String normalizedQuery,
            ConversationHistorySearch.Callback callback) {
        Map<Long, byte[]> keys = new LinkedHashMap<>();
        ensureSearchHistoryKeys(conversation, generation, page, 0, keys, () -> cryptoIo.execute(() -> {
            ArrayList<ConversationHistorySearch.Match> matches = new ArrayList<>();
            int unreadable = 0;
            try {
                if (!isCurrentConversationSearch(conversation, generation)) return;
                for (DecryptedMessage message : decryptMessages(conversation, page, keys)) {
                    if (message.decryptionFailed) {
                        unreadable++;
                        continue;
                    }
                    String searchable = searchMessageText(message);
                    if (ConversationHistorySearch.containsWholeNormalizedQuery(searchable, normalizedQuery)) {
                        matches.add(new ConversationHistorySearch.Match(message.wire, searchable));
                    }
                }
                callback.onSuccess(new ConversationHistorySearch.ProcessedPage(matches, unreadable));
            } catch (Exception exception) {
                callback.onFailure(exception);
            } finally {
                for (byte[] key : keys.values()) if (key != null) java.util.Arrays.fill(key, (byte) 0);
            }
        }));
    }

    private void ensureSearchHistoryKeys(Models.Conversation conversation, int generation,
            List<Models.WireMessage> messages, int index, Map<Long, byte[]> keys, Runnable completion) {
        if (!isCurrentConversationSearch(conversation, generation)) {
            for (byte[] key : keys.values()) if (key != null) java.util.Arrays.fill(key, (byte) 0);
            return;
        }
        while (index < messages.size()) {
            Models.WireMessage message = messages.get(index);
            if (message.protocolVersion >= 2 && !keys.containsKey(message.membershipVersion)) break;
            index++;
        }
        if (index >= messages.size()) {
            completion.run();
            return;
        }
        Models.WireMessage message = messages.get(index);
        int nextIndex = index + 1;
        conversationKeys.keyForVersion(conversation.id, message.membershipVersion, identity,
                new ConversationKeyManager.Callback() {
                    @Override public void onSuccess(byte[] rootKey) {
                        keys.put(message.membershipVersion, rootKey);
                        ensureSearchHistoryKeys(conversation, generation, messages, nextIndex, keys, completion);
                    }

                    @Override public void onFailure(ApiClient.ApiFailure failure) {
                        keys.put(message.membershipVersion, null);
                        handleAuthFailure(failure);
                        ensureSearchHistoryKeys(conversation, generation, messages, nextIndex, keys, completion);
                    }
                });
    }

    private String searchMessageText(DecryptedMessage message) {
        if (!"ATTACHMENT".equals(message.wire.packetKind)) return message.plaintext;
        AttachmentMeta meta = attachmentMeta(message.plaintext, message.wire.attachmentIds);
        return meta == null ? "" : meta.name;
    }

    private String searchSenderName(Models.WireMessage message, Models.Conversation conversation) {
        if (conversation == null) return "Thành viên";
        if (identity != null && message.senderDeviceId.equals(identity.deviceId())) return "Bạn";
        if (!"GROUP".equals(conversation.type)) return conversationRowTitle(conversation);
        String name = message.senderUserId == null
                ? null : conversation.memberDisplayNames.get(message.senderUserId);
        return name == null || name.isBlank() ? "Thành viên" : name;
    }

    private void handleConversationAccessFailure(Exception failure) {
        if (!(failure instanceof ApiClient.ApiFailure apiFailure)) return;
        if (apiFailure.httpStatus() == 403 || apiFailure.httpStatus() == 404) {
            showToast("Bạn không còn quyền truy cập cuộc trò chuyện này.");
            refreshConversationCache();
            showHome(Tab.CHATS);
        } else {
            handleAuthFailure(apiFailure);
        }
    }

    private void hideSoftKeyboard(View view) {
        if (view == null) return;
        InputMethodManager manager = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (manager != null) manager.hideSoftInputFromWindow(view.getWindowToken(), 0);
        view.clearFocus();
    }

    private boolean isCurrentConversationSearch(Models.Conversation conversation, int generation) {
        return generation == conversationSearchGeneration
                && conversationSearchActive
                && selectedConversation != null
                && selectedConversation.id.equals(conversation.id);
    }

    private void cancelConversationHistorySearch() {
        if (pendingConversationSearch != null) {
            mainHandler.removeCallbacks(pendingConversationSearch);
            pendingConversationSearch = null;
        }
        if (conversationHistorySearch != null) {
            conversationHistorySearch.cancel();
            conversationHistorySearch = null;
        }
    }

    private void renderConversationSearchResults(boolean resetPage) {
        if (!conversationSearchActive || messageColumn == null) return;
        messageColumn.removeAllViews();
        if (resetPage) conversationSearchPageIndex = 0;
        String query = conversationSearchQuery == null ? "" : conversationSearchQuery.trim();
        if (query.isEmpty()) {
            messageColumn.addView(Ui.muted(this, "Nhập từ khóa để tìm trong lịch sử tin nhắn."), Ui.matchWidthWrap());
            return;
        }
        String progress = conversationSearchHistoryLoading
                ? "Đang quét lịch sử · đã kiểm tra " + conversationSearchScannedMessages + " tin"
                : conversationSearchHistoryPartial
                        ? "Kết quả một phần · " + conversationSearchScannedMessages + " tin đã kiểm tra"
                        : !networkAvailable
                                ? "Đã tìm hết lịch sử trên thiết bị · " + conversationSearchScannedMessages + " tin"
                                : "Đã quét hết lịch sử · " + conversationSearchScannedMessages + " tin";
        messageColumn.addView(Ui.muted(this, progress), Ui.matchWidthWrap());
        if (conversationSearchHistoryPartial) {
            messageColumn.addView(Ui.muted(this,
                    "Một phần lịch sử chưa thể kiểm tra; kết quả có thể chưa đầy đủ."), Ui.matchWidthWrap());
        }
        if (conversationSearchMessages.isEmpty()) {
            String empty = conversationSearchHistoryLoading
                    ? "Đang tìm trong các tin đã lưu…"
                    : conversationSearchHistoryPartial
                            ? "Không tìm thấy trong phần lịch sử có thể kiểm tra."
                            : "Không tìm thấy tin nhắn phù hợp.";
            TextView state = Ui.muted(this, empty);
            state.setMinHeight(Ui.dp(this, 72));
            state.setGravity(Gravity.CENTER_VERTICAL);
            messageColumn.addView(state, Ui.matchWidthWrap());
            if (conversationSearchHistoryPartial && !conversationSearchHistoryLoading) {
                Button retry = Ui.secondaryButton(this, "Thử lại tìm kiếm");
                retry.setOnClickListener(view -> {
                    scheduleConversationHistorySearch(conversationSearchQuery);
                    startConversationHistorySearchNow();
                });
                messageColumn.addView(retry, Ui.matchWidthWrap());
            }
            return;
        }
        final int resultPageSize = 50;
        int pageCount = (conversationSearchMessages.size() + resultPageSize - 1) / resultPageSize;
        conversationSearchPageIndex = Math.max(0, Math.min(conversationSearchPageIndex, pageCount - 1));
        int start = conversationSearchPageIndex * resultPageSize;
        int end = Math.min(conversationSearchMessages.size(), start + resultPageSize);
        for (int index = start; index < end; index++) {
            ConversationHistorySearch.Match match = conversationSearchMessages.get(index);
            DecryptedMessage message = new DecryptedMessage(match.message, match.plaintext);
            String body = displayMessageText(message);
            String sender = messageSenderName(message, selectedConversation);
            messageColumn.addView(conversationSearchResultRow(match, sender, body), Ui.matchWidthWrap());
            View divider = new View(this);
            divider.setBackgroundColor(getColor(R.color.chat_divider));
            LinearLayout.LayoutParams dividerParams = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 4));
            dividerParams.leftMargin = Ui.dp(this, 72);
            messageColumn.addView(divider, dividerParams);
        }
        LinearLayout navigation = Ui.row(this, 8);
        Button previous = Ui.secondaryButton(this, "Trước");
        previous.setEnabled(conversationSearchPageIndex > 0);
        previous.setOnClickListener(view -> {
            if (conversationSearchPageIndex > 0) conversationSearchPageIndex--;
            renderConversationSearchResults(false);
        });
        TextView range = Ui.muted(this, (start + 1) + "–" + end + " / " + conversationSearchMessages.size());
        range.setGravity(Gravity.CENTER);
        Button next = Ui.secondaryButton(this, "Tiếp");
        next.setEnabled(conversationSearchPageIndex + 1 < pageCount);
        next.setOnClickListener(view -> {
            if (conversationSearchPageIndex + 1 < pageCount) conversationSearchPageIndex++;
            renderConversationSearchResults(false);
        });
        navigation.addView(previous, new LinearLayout.LayoutParams(0, Ui.dp(this, 44), 1));
        navigation.addView(range, new LinearLayout.LayoutParams(0, Ui.dp(this, 44), 1));
        navigation.addView(next, new LinearLayout.LayoutParams(0, Ui.dp(this, 44), 1));
        messageColumn.addView(navigation, Ui.matchWidthWrap());
        if (conversationSearchHistoryPartial && !conversationSearchHistoryLoading) {
            Button retry = Ui.secondaryButton(this, "Thử lại tìm kiếm");
            retry.setOnClickListener(view -> {
                scheduleConversationHistorySearch(conversationSearchQuery);
                startConversationHistorySearchNow();
            });
            messageColumn.addView(retry, Ui.matchWidthWrap());
        }
    }

    private View conversationSearchResultRow(
            ConversationHistorySearch.Match match, String sender, String body) {
        DecryptedMessage message = new DecryptedMessage(match.message, match.plaintext);
        LinearLayout row = Ui.row(this, 0);
        row.setPadding(Ui.dp(this, 8), Ui.dp(this, 12), Ui.dp(this, 8), Ui.dp(this, 12));
        row.setMinimumHeight(Ui.dp(this, 72));
        View avatar = messageAvatar(message, avatarNameForMessage(message, sender));
        LinearLayout.LayoutParams avatarParams = new LinearLayout.LayoutParams(Ui.dp(this, 48), Ui.dp(this, 48));
        avatarParams.rightMargin = Ui.dp(this, 12);
        row.addView(avatar, avatarParams);
        LinearLayout text = Ui.column(this, 3);
        TextView title = Ui.titleSmall(this, sender);
        title.setTextSize(16);
        title.setMaxLines(1);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        TextView preview = Ui.muted(this, body.replace('\n', ' ').replace('\r', ' '));
        preview.setMaxLines(1);
        preview.setEllipsize(android.text.TextUtils.TruncateAt.END);
        text.addView(title, Ui.matchWidthWrap());
        text.addView(preview, Ui.matchWidthWrap());
        row.addView(text, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        TextView time = Ui.muted(this, formatMessageTime(message));
        time.setTextSize(12);
        time.setGravity(Gravity.TOP | Gravity.END);
        row.addView(time, Ui.wrap());
        row.setOnClickListener(view -> openConversationSearchHit(match));
        return row;
    }

    private void openConversationSearchHit(ConversationHistorySearch.Match selected) {
        Models.Conversation conversation = selectedConversation;
        String accountId = currentAccountId();
        if (conversation == null || accountId == null || selected == null) return;
        cancelConversationHistorySearch();
        conversationSearchGeneration++;
        hideSoftKeyboard(conversationSearchField);
        conversationSearchActive = false;
        conversationSearchQuery = "";
        conversationSearchField.setText("");
        conversationSearchField.setVisibility(View.GONE);
        conversationTitle.setVisibility(View.VISIBLE);
        conversationComposer.setVisibility(View.VISIBLE);
        conversationSearchButton.setContentDescription("Tìm tin nhắn trong cuộc trò chuyện");
        conversationSearchScroll.setVisibility(View.GONE);
        conversationTimelineView.setVisibility(View.VISIBLE);
        conversationSearchMessages.clear();
        conversationHistoryContextMode = true;
        conversationViewGeneration++;
        pendingConversationHighlightSequence = selected.message.sequenceNumber;
        conversationMessages.clear();
        lastRenderedFirstSequence = 0;
        lastRenderedLastSequence = 0;
        setConversationContextStatus();
        chatRepository.loadMessageContext(accountId, conversation.id, selected.message.sequenceNumber,
                new ChatRepository.Callback<>() {
                    @Override public void onSuccess(List<Models.WireMessage> messages) {
                        if (selectedConversation == null || !selectedConversation.id.equals(conversation.id)
                                || !conversationHistoryContextMode) return;
                        if (messages == null || messages.isEmpty()) {
                            setChatStatus("Không tìm thấy vùng tin đã lưu. Chạm để về tin mới nhất.");
                            return;
                        }
                        ensureHistoryKeys(conversation, false, List.copyOf(messages), 0,
                                new LinkedHashMap<>(), conversationViewGeneration);
                    }

                    @Override public void onFailure(Exception failure) {
                        if (selectedConversation != null && selectedConversation.id.equals(conversation.id)) {
                            setChatStatus("Chưa mở được đoạn lịch sử đã lưu.");
                        }
                    }
                });
    }

    private void setConversationContextStatus() {
        if (chatStatus == null) return;
        setChatStatus("Đang xem đoạn lịch sử · chạm để về tin mới nhất");
        chatStatus.setOnClickListener(view -> returnToLatestConversation());
    }

    private void returnToLatestConversation() {
        Models.Conversation conversation = selectedConversation;
        String accountId = currentAccountId();
        if (conversation == null || accountId == null || !conversationHistoryContextMode) return;
        conversationHistoryContextMode = false;
        conversationViewGeneration++;
        pendingConversationHighlightSequence = 0;
        conversationMessages.clear();
        lastRenderedFirstSequence = 0;
        lastRenderedLastSequence = 0;
        int viewGeneration = conversationViewGeneration;
        if (chatStatus != null) chatStatus.setOnClickListener(null);
        renderConversationTimeline();
        setChatStatus("Đang tải tin mới nhất đã lưu…");
        chatRepository.readCachedLatestMessages(accountId, conversation.id, ChatRepository.HISTORY_PAGE_SIZE,
                new ChatRepository.Callback<>() {
                    @Override public void onSuccess(List<Models.WireMessage> messages) {
                        if (viewGeneration != conversationViewGeneration || selectedConversation == null
                                || !selectedConversation.id.equals(conversation.id) || conversationHistoryContextMode
                                || messages == null || messages.isEmpty()) return;
                        ensureHistoryKeys(conversation, false, List.copyOf(messages), 0,
                                new LinkedHashMap<>(), viewGeneration);
                    }

                    @Override public void onFailure(Exception failure) {
                        if (viewGeneration == conversationViewGeneration && selectedConversation != null
                                && selectedConversation.id.equals(conversation.id)) {
                            setChatStatus("Chưa đọc được tin đã lưu trên thiết bị.");
                        }
                    }
                });
        chatRepository.loadLatestMessages(accountId, conversation.id, new ChatRepository.Callback<>() {
            @Override public void onSuccess(ChatRepository.HistoryPage page) { }
            @Override public void onFailure(Exception failure) {
                if (selectedConversation != null && selectedConversation.id.equals(conversation.id)) {
                    setChatStatus("Chưa cập nhật được tin mới nhất; tin đã lưu vẫn có thể xem.");
                }
            }
        });
        chatRepository.syncConversation(accountId, conversation.id, null);
    }

    private void addUniqueMessages(List<DecryptedMessage> destination, List<DecryptedMessage> additions) {
        Set<Long> sequences = new HashSet<>();
        for (DecryptedMessage existing : destination) sequences.add(existing.wire.sequenceNumber);
        for (DecryptedMessage addition : additions) {
            if (sequences.add(addition.wire.sequenceNumber)) destination.add(addition);
        }
        destination.sort((left, right) -> Long.compare(left.wire.sequenceNumber, right.wire.sequenceNumber));
    }

    private void loadMessages(Models.Conversation conversation, boolean append) {
        if (selectedConversation == null || !selectedConversation.id.equals(conversation.id)) {
            return;
        }
        String accountId = currentAccountId();
        if (accountId == null) return;
        if (!append && conversationMessages.isEmpty() && conversationTimelineView != null && !conversationSearchActive) {
            setChatStatus("Đang tải tin nhắn đã lưu…");
        }
        chatRepository.syncConversation(accountId, conversation.id, new ChatRepository.Callback<>() {
            @Override
            public void onSuccess(Void ignored) {
                if (selectedConversation != null && selectedConversation.id.equals(conversation.id)) {
                    setChatStatus(realtimeConnected ? "● Đã đồng bộ · realtime đang hoạt động" : "Đã đồng bộ tin nhắn mới");
                }
            }

            @Override
            public void onFailure(Exception failure) {
                if (selectedConversation != null && selectedConversation.id.equals(conversation.id)) {
                    if (failure instanceof ApiClient.ApiFailure apiFailure
                            && (apiFailure.httpStatus() == 403 || apiFailure.httpStatus() == 404)) {
                        showToast("Bạn không còn quyền truy cập cuộc trò chuyện này.");
                        refreshConversationCache();
                        showHome(Tab.CHATS);
                        return;
                    }
                    setChatStatus(conversationMessages.isEmpty()
                            ? "Không thể đồng bộ lúc này. Tin nhắn đã lưu vẫn có thể xem."
                            : "Hiển thị tin nhắn đã lưu trên thiết bị.");
                }
                if (failure instanceof ApiClient.ApiFailure apiFailure) handleAuthFailure(apiFailure);
            }
        });
    }

    private void observeConversationMessages(Models.Conversation conversation) {
        String accountId = currentAccountId();
        if (accountId == null) return;
        conversationMessagesSource = chatRepository.observeLatestMessages(
                accountId, conversation.id, ChatRepository.HISTORY_PAGE_SIZE);
        conversationMessagesObserver = messages -> {
            if (selectedConversation == null || !selectedConversation.id.equals(conversation.id)
                    || messages == null || conversationHistoryContextMode) return;
            if (messages.isEmpty()) {
                if (conversationMessages.isEmpty()) renderConversationTimeline();
                return;
            }
            ensureHistoryKeys(conversation, false, List.copyOf(messages), 0,
                    new LinkedHashMap<>(), conversationViewGeneration);
        };
        conversationMessagesSource.observeForever(conversationMessagesObserver);
    }

    private void observeConversationOutbox(Models.Conversation conversation) {
        String accountId = currentAccountId();
        if (accountId == null) return;
        conversationOutboxSource = chatRepository.observeOutbox(accountId, conversation.id);
        conversationOutboxObserver = rows -> {
            List<MessageOutboxEntity> safeRows = rows == null ? List.of() : List.copyOf(rows);
            cryptoIo.execute(() -> {
                ArrayList<DecryptedMessage> decrypted = new ArrayList<>();
                for (MessageOutboxEntity row : safeRows) {
                    byte[] key = null;
                    try {
                        key = conversationKeyStore.loadAcknowledged(
                                conversation.id, row.membershipVersion);
                        if (key == null) continue;
                        Models.WireMessage wire = row.toPendingWireMessage();
                        String plaintext = MessageCrypto.decryptConversationPayload(
                                key, conversation.id, wire.senderDeviceId, wire.clientMessageId,
                                wire.membershipVersion, wire.packetKind, wire.nonce, wire.ciphertext);
                        decrypted.add(new DecryptedMessage(wire, plaintext, true, row.state));
                    } catch (Exception exception) {
                        // A queued item stays encrypted and visible as unavailable if its local key is gone.
                    } finally {
                        if (key != null) java.util.Arrays.fill(key, (byte) 0);
                    }
                }
                runOnUiThread(() -> {
                    if (selectedConversation == null || !selectedConversation.id.equals(conversation.id)
                            || conversationTimelineView == null) return;
                    maybeRefreshConversationAfterStaleOutbox(accountId, conversation, safeRows);
                    pendingConversationMessages.clear();
                    pendingConversationMessages.addAll(decrypted);
                    if (conversationSearchActive) renderConversationSearchResults(false);
                    else if (!conversationHistoryContextMode) renderConversationTimeline();
                });
            });
        };
        conversationOutboxSource.observeForever(conversationOutboxObserver);
    }

    private void maybeRefreshConversationAfterStaleOutbox(String accountId,
            Models.Conversation cachedConversation, List<MessageOutboxEntity> rows) {
        if (!networkAvailable || !accountId.equals(currentAccountId())
                || selectedConversation == null || !selectedConversation.id.equals(cachedConversation.id)) return;
        boolean staleVersionWaiting = false;
        for (MessageOutboxEntity row : rows) {
            if (MessageOutboxEntity.WAITING_FOR_KEY_REFRESH.equals(row.state)
                    && row.membershipVersion == cachedConversation.membershipVersion) {
                staleVersionWaiting = true;
                break;
            }
        }
        if (!staleVersionWaiting) return;
        String refreshKey = accountId + ":" + cachedConversation.id + ":" + cachedConversation.membershipVersion;
        if (!refreshedStaleOutboxVersions.add(refreshKey)) return;
        chatRepository.syncConversations(accountId, new ChatRepository.Callback<>() {
            @Override public void onSuccess(Void ignored) {
                if (!accountId.equals(currentAccountId())) return;
                LiveData<List<Models.Conversation>> source = chatRepository.observeConversations(accountId);
                source.observeForever(new Observer<>() {
                    private boolean handled;

                    @Override public void onChanged(List<Models.Conversation> conversations) {
                        if (handled || conversations == null) return;
                        handled = true;
                        source.removeObserver(this);
                        if (!accountId.equals(currentAccountId()) || selectedConversation == null
                                || !selectedConversation.id.equals(cachedConversation.id)) return;
                        for (Models.Conversation updated : conversations) {
                            if (!updated.id.equals(cachedConversation.id)) continue;
                            selectedConversation = updated;
                            if (conversationTitle != null) conversationTitle.setText(conversationRowTitle(updated));
                            setChatStatus("Chưa gửi tin cũ: khóa đã cập nhật; hãy gửi lại bằng khóa mới.");
                            return;
                        }
                        setChatStatus("Chưa thể gửi tin chờ: hội thoại không còn trong danh sách máy chủ.");
                    }
                });
            }

            @Override public void onFailure(Exception failure) {
                refreshedStaleOutboxVersions.remove(refreshKey);
                if (failure instanceof ApiClient.ApiFailure apiFailure) handleAuthFailure(apiFailure);
            }
        });
    }

    private void loadOlderConversationMessages(Models.Conversation conversation) {
        String accountId = currentAccountId();
        if (accountId == null || conversationOlderPageLoading || !conversationHistoryHasMore) return;
        long beforeSequence = conversationMessages.stream()
                .mapToLong(message -> message.wire.sequenceNumber)
                .filter(sequence -> sequence > 0).min().orElse(0);
        if (beforeSequence < 1) return;
        if (conversationOlderAttemptedBefore == beforeSequence) return;
        conversationOlderPageLoading = true;
        setChatStatus("Đang tải tin cũ hơn…");
        chatRepository.loadOlderMessages(accountId, conversation.id, beforeSequence, new ChatRepository.Callback<>() {
            @Override
            public void onSuccess(ChatRepository.HistoryPage page) {
                conversationOlderPageLoading = false;
                if (selectedConversation == null || !selectedConversation.id.equals(conversation.id)) return;
                ChatRepository.HistoryPage safePage = page == null
                        ? new ChatRepository.HistoryPage(List.of(), false, false, true, null) : page;
                if (safePage.refreshFailure != null) {
                    handleConversationAccessFailure(safePage.refreshFailure);
                    if (selectedConversation == null || !selectedConversation.id.equals(conversation.id)) return;
                }
                conversationHistoryHasMore = safePage.hasMore;
                if (safePage.refreshFailure != null) conversationOlderAttemptedBefore = beforeSequence;
                else conversationOlderAttemptedBefore = 0;
        ArrayList<Models.WireMessage> older = new ArrayList<>();
        for (Models.WireMessage message : safePage.messages) {
            if (message.sequenceNumber < beforeSequence) older.add(message);
        }
                if (!older.isEmpty()) {
                    ensureHistoryKeys(conversation, true, older, 0,
                            new LinkedHashMap<>(), conversationViewGeneration);
                }
                if (safePage.refreshFailure != null) {
                    if (safePage.historyComplete && safePage.messages.isEmpty()) {
                        setChatStatus("Đã tới đầu lịch sử bạn có thể xem.");
                    } else {
                        setChatStatus(safePage.messages.isEmpty()
                                ? "Chưa có tin cũ trên thiết bị. Kết nối mạng để tải tiếp."
                                : "Đang xem tin đã lưu · cần mạng để tải lịch sử cũ hơn.");
                    }
                } else if (!safePage.hasMore) {
                    setChatStatus("Đã tới đầu lịch sử bạn có thể xem.");
                } else {
                    setChatStatus(realtimeConnected ? "● realtime đang hoạt động" : "Hiển thị tin nhắn đã lưu trên thiết bị.");
                }
            }

            @Override
            public void onFailure(Exception failure) {
                conversationOlderPageLoading = false;
                if (selectedConversation != null && selectedConversation.id.equals(conversation.id)) {
                    conversationOlderAttemptedBefore = beforeSequence;
                    setChatStatus("Chưa tải được tin cũ. Tin nhắn đã lưu vẫn có thể xem.");
                }
                handleConversationAccessFailure(failure);
            }
        });
    }

    private void ensureHistoryKeys(Models.Conversation conversation, boolean append,
            List<Models.WireMessage> messages, int index, Map<Long, byte[]> keys, int viewGeneration) {
        if (viewGeneration != conversationViewGeneration) {
            zeroHistoryKeys(keys);
            return;
        }
        while (index < messages.size() && messages.get(index).protocolVersion < 2) index++;
        if (index >= messages.size()) {
            cryptoIo.execute(() -> decryptAndRender(conversation, append, messages, keys, viewGeneration));
            return;
        }
        Models.WireMessage message = messages.get(index);
        if (keys.containsKey(message.membershipVersion)) {
            ensureHistoryKeys(conversation, append, messages, index + 1, keys, viewGeneration);
            return;
        }
        int nextIndex = index + 1;
        conversationKeys.keyForVersion(conversation.id, message.membershipVersion, identity,
                new ConversationKeyManager.Callback() {
                    @Override
                    public void onSuccess(byte[] rootKey) {
                        keys.put(message.membershipVersion, rootKey);
                        ensureHistoryKeys(conversation, append, messages, nextIndex, keys, viewGeneration);
                    }

                    @Override
                    public void onFailure(ApiClient.ApiFailure failure) {
                        if (viewGeneration != conversationViewGeneration) {
                            zeroHistoryKeys(keys);
                            return;
                        }
                        cryptoIo.execute(() -> decryptAndRender(conversation, append, messages, keys, viewGeneration));
                        handleAuthFailure(failure);
                    }
                });
    }

    private static void zeroHistoryKeys(Map<Long, byte[]> keys) {
        for (byte[] key : keys.values()) if (key != null) java.util.Arrays.fill(key, (byte) 0);
        keys.clear();
    }

    private void decryptAndRender(Models.Conversation conversation, boolean append,
            List<Models.WireMessage> messages, Map<Long, byte[]> conversationKeyByVersion, int viewGeneration) {
        if (viewGeneration != conversationViewGeneration) {
            zeroHistoryKeys(conversationKeyByVersion);
            return;
        }
        List<DecryptedMessage> decrypted = decryptMessages(conversation, messages, conversationKeyByVersion);
        long newest = lastMessageSequence;
        for (Models.WireMessage message : messages) newest = Math.max(newest, message.sequenceNumber);
        zeroHistoryKeys(conversationKeyByVersion);
        long finalNewest = newest;
        runOnUiThread(() -> {
            if (viewGeneration != conversationViewGeneration
                    || selectedConversation == null || !selectedConversation.id.equals(conversation.id)
                    || conversationTimelineView == null) {
                return;
            }
            if (conversationHistoryContextMode && conversationSearchActive) return;
            addUniqueMessages(conversationMessages, decrypted);
            lastMessageSequence = Math.max(lastMessageSequence, finalNewest);
            if (!conversationHistoryContextMode) {
                setChatStatus(realtimeConnected ? "● realtime · đã đồng bộ" : "○ REST · đã đồng bộ");
            }
            if (conversationSearchActive) renderConversationSearchResults(false);
            else renderConversationTimeline();
        });
    }

    private List<DecryptedMessage> decryptMessages(Models.Conversation conversation,
            List<Models.WireMessage> messages, Map<Long, byte[]> conversationKeyByVersion) {
        List<DecryptedMessage> decrypted = new ArrayList<>();
        for (Models.WireMessage message : messages) {
            String plaintext;
            boolean decryptionFailed = false;
            try {
                if (message.protocolVersion >= 2) {
                    byte[] key = conversationKeyByVersion.get(message.membershipVersion);
                    if (key == null) throw new IllegalStateException("Conversation key is unavailable.");
                    plaintext = MessageCrypto.decryptConversationPayload(
                            key, conversation.id, message.senderDeviceId, message.clientMessageId,
                            message.membershipVersion, message.packetKind, message.nonce, message.ciphertext);
                } else {
                    plaintext = MessageCrypto.decryptText(
                            identities, identity, conversation.id, message.senderDeviceId, message.clientMessageId,
                            message.membershipVersion, message.packetKind, message.nonce, message.ciphertext,
                            message.ownEnvelope);
                }
            } catch (Exception exception) {
                plaintext = "Không thể mở khoá nội dung bằng thiết bị hiện tại.";
                decryptionFailed = true;
            }
            decrypted.add(new DecryptedMessage(message, plaintext, false, null, decryptionFailed));
        }
        return decrypted;
    }

    private void renderConversationTimeline() {
        if (conversationTimelineView == null || conversationTimelineAdapter == null || conversationSearchActive) return;
        List<DecryptedMessage> timeline = visibleConversationMessages();
        List<TimelineRow> previousRows = new ArrayList<>(conversationTimelineRows);
        int previousFirstVisible = conversationTimelineView.getFirstVisiblePosition();
        View previousAnchorView = conversationTimelineView.getChildAt(0);
        int previousAnchorTop = previousAnchorView == null ? 0 : previousAnchorView.getTop();
        String previousAnchorKey = previousFirstVisible >= 0 && previousFirstVisible < previousRows.size()
                ? previousRows.get(previousFirstVisible).key : null;
        UUID renderedConversationId = selectedConversation == null ? null : selectedConversation.id;
        long previousFirstSequence = lastRenderedFirstSequence;
        long previousLastSequence = lastRenderedLastSequence;
        int previousPendingCount = lastRenderedPendingCount;
        boolean wasNearBottom = conversationTimelineView.getCount() == 0
                || conversationTimelineView.getLastVisiblePosition() >= conversationTimelineView.getCount() - 2;
        long firstSequence = conversationMessages.stream()
                .mapToLong(message -> message.wire.sequenceNumber).filter(sequence -> sequence > 0)
                .min().orElse(0);
        long lastSequence = conversationMessages.stream()
                .mapToLong(message -> message.wire.sequenceNumber).filter(sequence -> sequence > 0)
                .max().orElse(0);
        int pendingCount = 0;
        for (DecryptedMessage message : timeline) if (message.pending) pendingCount++;
        final int renderedPendingCount = pendingCount;
        boolean wasEmpty = previousLastSequence == 0 && previousPendingCount == 0;
        boolean prependedOlderHistory = previousFirstSequence > 0
                && firstSequence > 0 && firstSequence < previousFirstSequence;
        conversationTimelineRows.clear();
        if (timeline.isEmpty()) {
            lastRenderedFirstSequence = 0;
            lastRenderedLastSequence = 0;
            lastRenderedPendingCount = 0;
            conversationTimelineRows.add(TimelineRow.empty("Chưa có tin nhắn được lưu trên thiết bị."));
        } else {
            lastRenderedFirstSequence = firstSequence;
            lastRenderedLastSequence = lastSequence;
            lastRenderedPendingCount = pendingCount;
            String previousDate = null;
            for (DecryptedMessage message : timeline) {
                String dateKey = messageDateKey(message);
                if (!dateKey.equals(previousDate)) {
                    conversationTimelineRows.add(TimelineRow.date(message, dateKey));
                    previousDate = dateKey;
                }
                conversationTimelineRows.add(TimelineRow.message(message));
            }
        }
        conversationTimelineAdapter.notifyDataSetChanged();
        conversationTimelineView.post(() -> {
            if (renderedConversationId == null || conversationTimelineView == null || selectedConversation == null
                    || !renderedConversationId.equals(selectedConversation.id)) return;
            if (pendingConversationHighlightSequence > 0) {
                scrollTimelineToSequence(pendingConversationHighlightSequence, true);
                pendingConversationHighlightSequence = 0;
                return;
            }
            if (prependedOlderHistory) {
                int anchorPosition = indexOfTimelineKey(previousAnchorKey);
                if (anchorPosition >= 0) conversationTimelineView.setSelectionFromTop(anchorPosition, previousAnchorTop);
            } else if (wasEmpty || (wasNearBottom && (lastSequence > previousLastSequence
                    || renderedPendingCount > previousPendingCount))) {
                conversationTimelineView.setSelection(Math.max(0, conversationTimelineRows.size() - 1));
            } else if (previousAnchorKey != null) {
                int anchorPosition = indexOfTimelineKey(previousAnchorKey);
                if (anchorPosition >= 0) conversationTimelineView.setSelectionFromTop(anchorPosition, previousAnchorTop);
            }
        });
    }

    private int indexOfTimelineKey(String key) {
        if (key == null) return -1;
        for (int index = 0; index < conversationTimelineRows.size(); index++) {
            if (key.equals(conversationTimelineRows.get(index).key)) return index;
        }
        return -1;
    }

    private void scrollTimelineToSequence(long sequence, boolean highlight) {
        int targetIndex = -1;
        for (int index = 0; index < conversationTimelineRows.size(); index++) {
            TimelineRow row = conversationTimelineRows.get(index);
            if (row.message != null && row.message.wire.sequenceNumber == sequence) {
                targetIndex = index;
                break;
            }
        }
        if (targetIndex < 0) return;
        int selectedIndex = targetIndex;
        conversationTimelineView.setSelection(selectedIndex);
        if (!highlight) return;
        conversationTimelineView.post(() -> {
            int childIndex = selectedIndex - conversationTimelineView.getFirstVisiblePosition();
            if (childIndex < 0 || childIndex >= conversationTimelineView.getChildCount()) return;
            View child = conversationTimelineView.getChildAt(childIndex);
            child.setAlpha(0.55f);
            child.animate().alpha(1f).setDuration(450).start();
        });
    }

    private final class ConversationTimelineAdapter extends BaseAdapter {
        @Override public int getCount() {
            return conversationTimelineRows.size();
        }

        @Override public Object getItem(int position) {
            return conversationTimelineRows.get(position);
        }

        @Override public long getItemId(int position) {
            return position;
        }

        @Override public View getView(int position, View convertView, ViewGroup parent) {
            TimelineRow row = conversationTimelineRows.get(position);
            if (row.message != null) {
                return row.dateHeader ? messageDateBadge(row.message) : messageBubble(row.message);
            }
            TextView empty = Ui.muted(MainActivity.this, row.emptyText);
            empty.setMinHeight(Ui.dp(MainActivity.this, 72));
            empty.setGravity(Gravity.CENTER_VERTICAL);
            empty.setPadding(Ui.dp(MainActivity.this, 16), 0, Ui.dp(MainActivity.this, 16), 0);
            return empty;
        }
    }

    private List<DecryptedMessage> visibleConversationMessages() {
        LinkedHashMap<UUID, DecryptedMessage> byClientMessageId = new LinkedHashMap<>();
        for (DecryptedMessage message : conversationMessages) {
            byClientMessageId.put(message.wire.clientMessageId, message);
        }
        if (!conversationHistoryContextMode) {
            for (DecryptedMessage message : pendingConversationMessages) {
                byClientMessageId.putIfAbsent(message.wire.clientMessageId, message);
            }
        }
        ArrayList<DecryptedMessage> timeline = new ArrayList<>(byClientMessageId.values());
        timeline.sort((left, right) -> {
            if (left.pending != right.pending) return left.pending ? 1 : -1;
            if (left.pending) {
                String leftTime = left.wire.createdAt == null ? "" : left.wire.createdAt;
                String rightTime = right.wire.createdAt == null ? "" : right.wire.createdAt;
                return leftTime.compareTo(rightTime);
            }
            return Long.compare(left.wire.sequenceNumber, right.wire.sequenceNumber);
        });
        return timeline;
    }

    private View messageDateBadge(DecryptedMessage message) {
        TextView badge = new TextView(this);
        badge.setText(formatMessageDate(message));
        badge.setTextColor(Color.WHITE);
        badge.setTextSize(12);
        badge.setGravity(Gravity.CENTER);
        badge.setPadding(Ui.dp(this, 12), Ui.dp(this, 4), Ui.dp(this, 12), Ui.dp(this, 4));
        badge.setClickable(false);
        badge.setLongClickable(false);
        badge.setFocusable(false);
        GradientDrawable background = new GradientDrawable();
        background.setColor(Color.rgb(164, 173, 169));
        background.setCornerRadius(Ui.dp(this, 16));
        badge.setBackground(background);
        LinearLayout.LayoutParams params = Ui.wrap();
        params.gravity = Gravity.CENTER_HORIZONTAL;
        params.topMargin = Ui.dp(this, 8);
        params.bottomMargin = Ui.dp(this, 8);
        return badgeWithParams(badge, params);
    }

    private View badgeWithParams(TextView badge, LinearLayout.LayoutParams params) {
        LinearLayout wrapper = Ui.row(this, 0);
        wrapper.setGravity(Gravity.CENTER);
        wrapper.setClickable(false);
        wrapper.setLongClickable(false);
        wrapper.setFocusable(false);
        wrapper.addView(badge, params);
        return wrapper;
    }

    private View messageBubble(DecryptedMessage message) {
        boolean own = message.wire.senderDeviceId.equals(identity.deviceId());
        boolean groupChat = selectedConversation != null && "GROUP".equals(selectedConversation.type);
        boolean groupIncoming = groupChat && !own;
        String senderName = messageSenderName(message, selectedConversation);
        String avatarName = avatarNameForMessage(message, senderName);
        LinearLayout outer = Ui.row(this, 0);
        outer.setGravity(own ? Gravity.END : Gravity.START);
        outer.setPadding(0, Ui.dp(this, 4), 0, Ui.dp(this, 4));
        View avatar = own ? null : messageAvatar(message, avatarName);
        LinearLayout.LayoutParams avatarParams = new LinearLayout.LayoutParams(Ui.dp(this, 36), Ui.dp(this, 36));
        avatarParams.gravity = Gravity.TOP;
        LinearLayout content = Ui.column(this, 3);
        content.setGravity(own ? Gravity.END : Gravity.START);
        int maxWidth = Math.max(Ui.dp(this, 172), getResources().getDisplayMetrics().widthPixels - Ui.dp(this, 112));
        int payloadMaxWidth = groupIncoming
                ? Math.max(Ui.dp(this, 120), maxWidth - Ui.dp(this, 28)) : maxWidth;
        TextView senderLabel = null;
        if (groupIncoming) {
            senderLabel = Ui.muted(this, senderName);
            senderLabel.setTextSize(12);
            senderLabel.setTextColor(getColor(R.color.primary_dark));
            senderLabel.setMaxWidth(payloadMaxWidth);
            senderLabel.setMaxLines(1);
            senderLabel.setEllipsize(android.text.TextUtils.TruncateAt.END);
        }
        AttachmentMeta attachment = "ATTACHMENT".equals(message.wire.packetKind)
                ? attachmentMeta(message.plaintext, message.wire.attachmentIds) : null;
        View bubble;
        if (attachment != null) {
            bubble = attachmentMessageBubble(message, attachment, own, payloadMaxWidth, groupIncoming);
        } else {
            TextView textBubble = Ui.body(this, displayMessageText(message));
            textBubble.setTextSize(16);
            textBubble.setTextColor(own ? Color.WHITE : getColor(R.color.ink));
            if (!groupIncoming) {
                textBubble.setBackgroundResource(own ? R.drawable.bg_message_self : R.drawable.bg_message_other);
            }
            textBubble.setMaxWidth(payloadMaxWidth);
            bubble = textBubble;
        }
        if (groupIncoming) {
            LinearLayout senderBubble = Ui.column(this, 0);
            senderBubble.setBackgroundResource(R.drawable.bg_message_other);
            senderBubble.addView(senderLabel, Ui.wrap());
            LinearLayout.LayoutParams payloadParams = Ui.wrap();
            payloadParams.topMargin = Ui.dp(this, 4);
            senderBubble.addView(bubble, payloadParams);
            bubble = senderBubble;
        }
        TextView time = Ui.muted(this, formatMessageTime(message));
        time.setTextSize(12);
        content.addView(bubble, Ui.wrap());
        LinearLayout.LayoutParams timeParams = Ui.wrap();
        timeParams.topMargin = Ui.dp(this, 4);
        content.addView(time, timeParams);
        if (message.pending) {
            String deliveryState = MessageOutboxEntity.WAITING_FOR_KEY_REFRESH.equals(message.outboxState)
                    ? "Khóa đã thay đổi · chọn nội dung để gửi lại"
                    : MessageOutboxEntity.FAILED.equals(message.outboxState)
                    ? "Chưa gửi · chạm để thử lại"
                    : MessageOutboxEntity.SENDING.equals(message.outboxState)
                    ? "Đang gửi…" : "Đang chờ gửi";
            TextView delivery = Ui.muted(this, deliveryState);
            delivery.setTextSize(12);
            if (MessageOutboxEntity.WAITING_FOR_KEY_REFRESH.equals(message.outboxState)) {
                if (bubble instanceof TextView textBubble) textBubble.setTextIsSelectable(true);
                delivery.setOnClickListener(view -> confirmRemoveStaleOutboxMessage(message.wire.clientMessageId));
                delivery.setContentDescription("Khóa đã thay đổi. Chọn nội dung để sao chép thủ công rồi gửi lại.");
            }
            content.addView(delivery, Ui.wrap());
        }
        LinearLayout.LayoutParams contentParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        if (own) {
            outer.addView(content, contentParams);
        } else {
            avatarParams.rightMargin = Ui.dp(this, 8);
            outer.addView(avatar, avatarParams);
            outer.addView(content, contentParams);
        }
        outer.setTag(message.wire.sequenceNumber);
        if (message.pending && MessageOutboxEntity.FAILED.equals(message.outboxState)) {
            outer.setOnClickListener(view -> retryPendingMessage(message.wire.clientMessageId));
            outer.setContentDescription("Tin nhắn chưa gửi. Chạm để thử lại.");
        }
        if (attachment != null && !isImageAttachment(attachment)) {
            bubble.setOnClickListener(view -> downloadAttachment(attachment));
            bubble.setContentDescription("Tải tệp " + attachment.name + ", "
                    + formatAttachmentSize(attachment.originalSize));
        }
        return outer;
    }

    private View attachmentMessageBubble(
            DecryptedMessage message, AttachmentMeta attachment, boolean own, int maxWidth,
            boolean groupIncoming) {
        if (isImageAttachment(attachment)) return imageAttachmentBubble(attachment, maxWidth);

        LinearLayout messageSurface = Ui.column(this, 0);
        if (!groupIncoming) {
            messageSurface.setBackgroundResource(own ? R.drawable.bg_message_self : R.drawable.bg_message_other);
            messageSurface.setPadding(Ui.dp(this, 8), Ui.dp(this, 8), Ui.dp(this, 8), Ui.dp(this, 8));
        }

        LinearLayout fileCard = Ui.row(this, 10);
        fileCard.setGravity(Gravity.CENTER_VERTICAL);
        fileCard.setMinimumWidth(Ui.dp(this, 176));
        fileCard.setBackgroundResource(own ? R.drawable.bg_attachment_sent : R.drawable.bg_attachment_received);
        fileCard.setPadding(Ui.dp(this, 12), Ui.dp(this, 8), Ui.dp(this, 12), Ui.dp(this, 8));

        ImageView fileIcon = new ImageView(this);
        fileIcon.setImageResource(R.drawable.ic_attach);
        fileIcon.setColorFilter(getColor(R.color.primary_dark));
        fileIcon.setContentDescription("Tệp đính kèm");
        fileCard.addView(fileIcon, new LinearLayout.LayoutParams(Ui.dp(this, 24), Ui.dp(this, 24)));

        LinearLayout fileDetails = Ui.column(this, 2);
        TextView fileName = Ui.body(this, attachment.name);
        fileName.setTextSize(16);
        fileName.setMaxLines(1);
        fileName.setEllipsize(android.text.TextUtils.TruncateAt.END);
        fileName.setMaxWidth(Math.max(Ui.dp(this, 76), maxWidth - Ui.dp(this, 88)));
        TextView fileSize = Ui.muted(this, formatAttachmentSize(attachment.originalSize));
        fileSize.setTextSize(12);
        fileSize.setMaxLines(1);
        fileDetails.addView(fileName, Ui.matchWidthWrap());
        fileDetails.addView(fileSize, Ui.matchWidthWrap());
        fileCard.addView(fileDetails, Ui.wrap());
        messageSurface.addView(fileCard, Ui.wrap());
        messageSurface.setContentDescription("Tệp " + attachment.name + ", "
                + formatAttachmentSize(attachment.originalSize));
        return messageSurface;
    }

    private View imageAttachmentBubble(AttachmentMeta attachment, int maxWidth) {
        Bitmap preview = attachmentPreviewBitmaps.get(attachment.attachmentId);
        if (preview != null && !preview.isRecycled()) {
            int imageWidth = Math.max(Ui.dp(this, 172), Math.min(maxWidth, Ui.dp(this, 280)));
            float imageAspectRatio = (float) preview.getHeight() / Math.max(1, preview.getWidth());
            int imageHeight = Math.max(1, Math.round(imageWidth * imageAspectRatio));
            int maxImageHeight = Ui.dp(this, 480);
            if (imageHeight > maxImageHeight) {
                imageHeight = maxImageHeight;
                imageWidth = Math.max(1, Math.round(imageHeight / imageAspectRatio));
            }

            FrameLayout imageFrame = new FrameLayout(this);
            imageFrame.setBackgroundResource(R.drawable.bg_attachment_image);
            imageFrame.setClipToOutline(true);
            imageFrame.setContentDescription("Ảnh: " + attachment.name);

            ImageView image = new ImageView(this);
            image.setImageBitmap(preview);
            image.setScaleType(ImageView.ScaleType.FIT_CENTER);
            imageFrame.addView(image, new FrameLayout.LayoutParams(imageWidth, imageHeight));
            return imageFrame;
        }

        int previewWidth = Math.max(Ui.dp(this, 172), Math.min(maxWidth, Ui.dp(this, 280)));
        FrameLayout previewFrame = new FrameLayout(this);
        previewFrame.setBackgroundResource(R.drawable.bg_attachment_image);
        previewFrame.setClipToOutline(true);
        if (!networkAvailable && !imagePreviewDownloads.contains(attachment.attachmentId)) {
            imagePreviewFailures.add(attachment.attachmentId);
            imagePreviewOfflineFailures.add(attachment.attachmentId);
        }
        boolean failed = imagePreviewFailures.contains(attachment.attachmentId);
        String failureMessage = imagePreviewOfflineFailures.contains(attachment.attachmentId)
                ? "Cần kết nối mạng để tải ảnh"
                : imagePreviewServerFailures.contains(attachment.attachmentId)
                        ? "Không kết nối được máy chủ · chạm để thử lại"
                        : "Không tải được ảnh · chạm để thử lại";
        TextView state = Ui.muted(this, failed ? failureMessage : "Đang tải ảnh…");
        state.setGravity(Gravity.CENTER);
        state.setMaxWidth(previewWidth);
        state.setPadding(Ui.dp(this, 12), Ui.dp(this, 8), Ui.dp(this, 12), Ui.dp(this, 8));
        previewFrame.addView(state, new FrameLayout.LayoutParams(
                previewWidth, Ui.dp(this, 180), Gravity.CENTER));
        previewFrame.setContentDescription("Ảnh trong tin nhắn: " + attachment.name);
        if (failed && !imagePreviewOfflineFailures.contains(attachment.attachmentId)) {
            previewFrame.setOnClickListener(view -> {
                imagePreviewFailures.remove(attachment.attachmentId);
                imagePreviewOfflineFailures.remove(attachment.attachmentId);
                imagePreviewServerFailures.remove(attachment.attachmentId);
                ensureAttachmentImagePreview(attachment);
                if (conversationTimelineAdapter != null) conversationTimelineAdapter.notifyDataSetChanged();
            });
        } else if (!failed) {
            ensureAttachmentImagePreview(attachment);
        }
        return previewFrame;
    }

    private void ensureAttachmentImagePreview(AttachmentMeta attachment) {
        UUID attachmentId = attachment.attachmentId;
        if (identity == null || attachmentDownloader == null
                || attachmentPreviewBitmaps.get(attachmentId) != null
                || imagePreviewDownloads.contains(attachmentId)
                || imagePreviewFailures.contains(attachmentId)) return;

        String requestedAccountId = currentAccountId();
        UUID requestedConversationId = selectedConversation == null ? null : selectedConversation.id;
        imagePreviewDownloads.add(attachmentId);
        attachmentDownloader.downloadAndDecryptPreview(attachmentId, identity, attachment.name,
                new AttachmentDownloader.Callback() {
                    @Override
                    public void onProgress(String ignored) {
                    }

                    @Override
                    public void onSuccess(File decryptedFile) {
                        int targetWidth = Math.max(1, Ui.dp(MainActivity.this, 280));
                        int targetHeight = Math.max(1, Ui.dp(MainActivity.this, 480));
                        imagePreviewIo.execute(() -> {
                            Bitmap decoded = decodeAttachmentPreview(decryptedFile, targetWidth, targetHeight);
                            if (decryptedFile.isFile()) decryptedFile.delete();
                            runOnUiThread(() -> {
                                imagePreviewDownloads.remove(attachmentId);
                                boolean sameAccount = requestedAccountId != null
                                        && requestedAccountId.equals(currentAccountId());
                                if (!sameAccount || isFinishing() || isDestroyed()) {
                                    if (decoded != null && !decoded.isRecycled()) decoded.recycle();
                                    return;
                                }
                                imagePreviewOfflineFailures.remove(attachmentId);
                                imagePreviewServerFailures.remove(attachmentId);
                                if (decoded == null) {
                                    imagePreviewFailures.add(attachmentId);
                                } else {
                                    imagePreviewFailures.remove(attachmentId);
                                    attachmentPreviewBitmaps.put(attachmentId, decoded);
                                }
                                if (requestedConversationId != null && selectedConversation != null
                                        && requestedConversationId.equals(selectedConversation.id)
                                        && conversationTimelineAdapter != null) {
                                    conversationTimelineAdapter.notifyDataSetChanged();
                                }
                            });
                        });
                    }

                    @Override
                    public void onFailure(String ignored) {
                        onFailure(ignored, AttachmentDownloader.FailureReason.OTHER);
                    }

                    @Override
                    public void onFailure(String ignored, AttachmentDownloader.FailureReason reason) {
                        runOnUiThread(() -> {
                            imagePreviewDownloads.remove(attachmentId);
                            if (requestedAccountId == null || !requestedAccountId.equals(currentAccountId())
                                    || isFinishing() || isDestroyed()) return;
                            imagePreviewFailures.add(attachmentId);
                            imagePreviewOfflineFailures.remove(attachmentId);
                            imagePreviewServerFailures.remove(attachmentId);
                            if (reason == AttachmentDownloader.FailureReason.NETWORK_UNAVAILABLE) {
                                imagePreviewOfflineFailures.add(attachmentId);
                            } else if (reason == AttachmentDownloader.FailureReason.SERVER_UNAVAILABLE) {
                                imagePreviewServerFailures.add(attachmentId);
                            }
                            if (requestedConversationId != null && selectedConversation != null
                                    && requestedConversationId.equals(selectedConversation.id)
                                    && conversationTimelineAdapter != null) {
                                conversationTimelineAdapter.notifyDataSetChanged();
                            }
                        });
                    }
                });
    }

    private Bitmap decodeAttachmentPreview(File file, int targetWidth, int targetHeight) {
        if (file == null || !file.isFile()) return null;
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(file.getAbsolutePath(), bounds);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = 1;
        while (bounds.outWidth / (options.inSampleSize * 2) > targetWidth
                || bounds.outHeight / (options.inSampleSize * 2) > targetHeight) {
            options.inSampleSize *= 2;
        }
        options.inPreferredConfig = Bitmap.Config.ARGB_8888;
        return BitmapFactory.decodeFile(file.getAbsolutePath(), options);
    }

    private boolean isImageAttachment(AttachmentMeta attachment) {
        if (attachment.mimeType != null && attachment.mimeType.toLowerCase(Locale.ROOT).startsWith("image/")) {
            return true;
        }
        String name = attachment.name == null ? "" : attachment.name.toLowerCase(Locale.ROOT);
        return name.endsWith(".jpg") || name.endsWith(".jpeg") || name.endsWith(".png")
                || name.endsWith(".gif") || name.endsWith(".webp") || name.endsWith(".bmp")
                || name.endsWith(".heic") || name.endsWith(".heif") || name.endsWith(".avif");
    }

    private String formatAttachmentSize(long bytes) {
        if (bytes < 0) return "Không rõ dung lượng";
        if (bytes < 1024) return bytes + " B";
        double size = bytes;
        String[] units = {"KB", "MB", "GB", "TB"};
        int unit = -1;
        do {
            size /= 1024d;
            unit++;
        } while (size >= 1024d && unit < units.length - 1);
        return new java.text.DecimalFormat("0.#").format(size) + " " + units[unit];
    }

    private void retryPendingMessage(UUID clientMessageId) {
        if (!networkAvailable) {
            showToast("Không có kết nối mạng.");
            return;
        }
        String accountId = currentAccountId();
        if (accountId == null) return;
        chatRepository.retryOutboxMessage(accountId, clientMessageId, new ChatRepository.Callback<>() {
            @Override public void onSuccess(Void ignored) {
                chatRepository.flushOutbox(accountId, new ChatRepository.Callback<>() {
                    @Override public void onSuccess(Void sent) { showToast("Đã gửi tin nhắn."); }
                    @Override public void onFailure(Exception failure) {
                        if (failure instanceof ApiClient.ApiFailure apiFailure) {
                            handleAuthFailure(apiFailure);
                            showFailureToast(apiFailure);
                        } else showToast("Chưa thể gửi tin nhắn. Hãy thử lại.");
                    }
                });
            }

            @Override public void onFailure(Exception failure) {
                showToast("Không thể chuẩn bị gửi lại tin nhắn.");
            }
        });
    }

    private void confirmRemoveStaleOutboxMessage(UUID clientMessageId) {
        new AlertDialog.Builder(this)
                .setTitle("Tin nhắn cần gửi lại")
                .setMessage("Khóa cuộc trò chuyện đã thay đổi nên bản tin này không thể gửi an toàn. Nhấn giữ nội dung để tự sao chép, gửi thành tin mới, rồi xóa bản chờ cũ.")
                .setNegativeButton("Giữ lại", null)
                .setPositiveButton("Xóa bản chờ", (dialog, which) -> {
                    String accountId = currentAccountId();
                    if (accountId == null) return;
                    chatRepository.removeOutboxMessage(accountId, clientMessageId,
                            new ChatRepository.Callback<>() {
                                @Override public void onSuccess(Void ignored) {
                                    showToast("Đã xóa tin nhắn chờ.");
                                }

                                @Override public void onFailure(Exception failure) {
                                    showToast("Không thể xóa tin nhắn chờ.");
                                }
                            });
                })
                .show();
    }

    private String messageSenderName(DecryptedMessage message, Models.Conversation conversation) {
        if (conversation == null) return "Thành viên";
        boolean own = identity != null && message.wire.senderDeviceId.equals(identity.deviceId());
        if (own) return "Bạn";
        if (!"GROUP".equals(conversation.type)) return conversationRowTitle(conversation);
        UUID senderUserId = message.wire.senderUserId;
        if (senderUserId == null) senderUserId = chatSenderUsersByDevice.get(message.wire.senderDeviceId);
        String name = senderUserId == null ? null : conversation.memberDisplayNames.get(senderUserId);
        return name == null || name.isBlank() ? "Thành viên" : name;
    }

    private String avatarNameForMessage(DecryptedMessage message, String senderName) {
        boolean own = identity != null && message.wire.senderDeviceId.equals(identity.deviceId());
        if (own && profile != null && profile.displayName != null && !profile.displayName.isBlank()) {
            return profile.displayName;
        }
        if (own) return "Bạn";
        if (selectedConversation != null && "GROUP".equals(selectedConversation.type)) return senderName;
        return selectedConversation == null ? senderName : conversationRowTitle(selectedConversation);
    }

    private View messageAvatar(DecryptedMessage message, String avatarName) {
        boolean own = identity != null && message.wire.senderDeviceId.equals(identity.deviceId());
        if (own && ownAvatarBitmap != null && !ownAvatarBitmap.isRecycled()) {
            ImageView image = new ImageView(this);
            image.setImageBitmap(ownAvatarBitmap);
            image.setScaleType(ImageView.ScaleType.CENTER_CROP);
            image.setBackgroundResource(R.drawable.bg_avatar_circle);
            image.setClipToOutline(true);
            image.setContentDescription("Ảnh đại diện của bạn");
            return image;
        }
        return homeListAvatar(avatarName);
    }

    private String messageDateKey(DecryptedMessage message) {
        try {
            return Instant.parse(message.wire.createdAt).atZone(ZoneId.systemDefault()).toLocalDate().toString();
        } catch (Exception ignored) {
            try {
                return LocalDate.parse(message.wire.createdAt.substring(0, 10)).toString();
            } catch (Exception ignoredAgain) {
                return "unknown-date";
            }
        }
    }

    private String formatMessageDate(DecryptedMessage message) {
        if ("unknown-date".equals(messageDateKey(message))) return "Không rõ ngày";
        try {
            return CHAT_DATE_FORMAT.format(Instant.parse(message.wire.createdAt).atZone(ZoneId.systemDefault()));
        } catch (Exception ignored) {
            return CHAT_DATE_FORMAT.format(LocalDate.parse(message.wire.createdAt.substring(0, 10)));
        }
    }

    private String formatMessageTime(DecryptedMessage message) {
        try {
            return CHAT_TIME_FORMAT.format(Instant.parse(message.wire.createdAt).atZone(ZoneId.systemDefault()));
        } catch (Exception ignored) {
            try {
                return CHAT_TIME_FORMAT.format(java.time.OffsetDateTime.parse(message.wire.createdAt)
                        .atZoneSameInstant(ZoneId.systemDefault()));
            } catch (Exception ignoredAgain) {
                return "--:--";
            }
        }
    }

    private String displayMessageText(DecryptedMessage message) {
        if (!"ATTACHMENT".equals(message.wire.packetKind)) {
            return message.plaintext;
        }
        AttachmentMeta meta = attachmentMeta(message.plaintext, message.wire.attachmentIds);
        return meta == null ? "Tệp đính kèm" : meta.name;
    }

    private AttachmentMeta attachmentMeta(String plaintext, List<UUID> attachmentIds) {
        try {
            JSONObject payload = new JSONObject(plaintext);
            JSONArray files = payload.getJSONArray("files");
            if (files.length() == 0) {
                return null;
            }
            JSONObject file = files.getJSONObject(0);
            UUID attachmentId = UUID.fromString(file.optString("attachmentId",
                    attachmentIds.isEmpty() ? "" : attachmentIds.get(0).toString()));
            long originalSize = file.has("originalSize") ? file.optLong("originalSize", -1) : -1;
            return new AttachmentMeta(attachmentId, file.optString("name", "Tệp đã mã hoá"),
                    file.optString("mimeType", null), originalSize);
        } catch (Exception ignored) {
            return attachmentIds.isEmpty() ? null
                    : new AttachmentMeta(attachmentIds.get(0), "Tệp đã mã hoá", null, -1);
        }
    }

    private void downloadAttachment(AttachmentMeta meta) {
        setChatStatus("Đang tải và giải mã " + meta.name + "…");
        attachmentDownloader.downloadAndDecrypt(meta.attachmentId, identity, meta.name, new AttachmentDownloader.Callback() {
            @Override
            public void onProgress(String status) {
                runOnUiThread(() -> setChatStatus(status));
            }

            @Override
            public void onSuccess(File decryptedFile) {
                runOnUiThread(() -> {
                    setChatStatus("");
                    showToast("Đã tải tệp về thiết bị.");
                });
            }

            @Override
            public void onFailure(String userMessage) {
                runOnUiThread(() -> {
                    setChatStatus("");
                    showFailureToast(userMessage, "Không thể tải tệp. Hãy thử lại.");
                });
            }
        });
    }

    private void openDocument(String mimeType, int requestCode) {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType(mimeType)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        startActivityForResult(intent, requestCode);
    }

    private void requestCamera() {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[] {Manifest.permission.CAMERA}, CAMERA_PERMISSION);
            return;
        }
        takePhoto();
    }

    private void takePhoto() {
        try {
            ContentValues values = new ContentValues();
            values.put(MediaStore.Images.Media.DISPLAY_NAME, "chatapp-" + System.currentTimeMillis() + ".jpg");
            values.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
            pendingCameraUri = getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
            if (pendingCameraUri == null) {
                throw new IllegalStateException("Không thể tạo vị trí chụp ảnh.");
            }
            Intent intent = new Intent(MediaStore.ACTION_IMAGE_CAPTURE)
                    .putExtra(MediaStore.EXTRA_OUTPUT, pendingCameraUri)
                    .addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivityForResult(intent, TAKE_PHOTO);
        } catch (Exception exception) {
            showToast("Không thể mở máy ảnh. Hãy kiểm tra quyền truy cập.");
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == CAMERA_PERMISSION) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                takePhoto();
            } else {
                showToast("Cần quyền máy ảnh để chụp ảnh.");
            }
        }
    }

    @Override
    @SuppressWarnings("deprecation")
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK) {
            if (requestCode == TAKE_PHOTO && pendingCameraUri != null) {
                getContentResolver().delete(pendingCameraUri, null, null);
                pendingCameraUri = null;
            }
            return;
        }
        Uri source = requestCode == TAKE_PHOTO ? pendingCameraUri : data == null ? null : data.getData();
        if (source == null) {
            showToast("Không nhận được tệp đã chọn.");
            return;
        }
        if (requestCode != TAKE_PHOTO && requestCode != PICK_AVATAR) {
            try {
                getContentResolver().takePersistableUriPermission(source, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (SecurityException ignored) {
                // The uploader reads immediately, so a provider need not offer a persistent grant.
            }
        }
        pendingCameraUri = null;
        if (requestCode == PICK_AVATAR) {
            openAvatarCrop(source);
            return;
        }
        uploadSelectedAttachment(source);
    }

    private void uploadSelectedAttachment(Uri source) {
        Models.Conversation conversation = selectedConversation;
        if (conversation == null) {
            showToast("Mở một cuộc trò chuyện trước khi chọn tệp.");
            return;
        }
        attachmentTransfer.uploadAndSend(source, conversation, identity, new AttachmentTransfer.Callback() {
            @Override
            public void onProgress(String status) {
                runOnUiThread(() -> setChatStatus(status));
            }

            @Override
            public void onSuccess() {
                runOnUiThread(() -> {
                    setChatStatus("");
                    showToast("Đã gửi tệp.");
                    loadMessages(conversation, true);
                });
            }

            @Override
            public void onFailure(String userMessage) {
                runOnUiThread(() -> {
                    setChatStatus("");
                    showFailureToast(userMessage, "Không thể gửi tệp. Hãy thử lại.");
                });
            }
        });
    }

    private void showAddChoice() {
        new AlertDialog.Builder(this)
                .setTitle("Thêm")
                .setItems(new CharSequence[] {"Thêm bạn", "Thêm nhóm"}, (dialog, which) -> {
                    if (which == 0) {
                        showHome(Tab.FRIENDS);
                    } else {
                        chooseGroupMembers();
                    }
                })
                .show();
    }

    private void openChatWithFriend(Models.Friend friend) {
        String accountId = currentAccountId();
        if (accountId == null) return;
        LiveData<List<Models.Conversation>> source = chatRepository.observeConversations(accountId);
        source.observeForever(new Observer<>() {
            private boolean handled;

            @Override
            public void onChanged(List<Models.Conversation> conversations) {
                if (handled) return;
                handled = true;
                source.removeObserver(this);
                if (!accountId.equals(currentAccountId()) || conversations == null) return;
                for (Models.Conversation conversation : conversations) {
                    if ("DIRECT".equals(conversation.type)
                            && conversation.memberUserIds.contains(friend.userId)) {
                        showConversation(conversation);
                        return;
                    }
                }
                if (!networkAvailable) {
                    showToast("Không có kết nối mạng.");
                    return;
                }
                createChatWithFriendOnline(friend);
            }
        });
    }

    private void createChatWithFriendOnline(Models.Friend friend) {
        api.createConversation("DIRECT", null, List.of(friend.userId), new ApiClient.Callback<>() {
            @Override
            public void onSuccess(Models.Conversation conversation) {
                refreshConversationCache();
                showConversation(conversation);
            }

            @Override
            public void onFailure(ApiClient.ApiFailure failure) {
                showFailureToast(failure);
                handleAuthFailure(failure);
            }
        });
    }

    private void chooseGroupMembers() {
        observeCachedFriendsOnce(friends -> showGroupCreationDialog(friends, ""));
    }

    private void observeCachedFriendsOnce(java.util.function.Consumer<List<Models.Friend>> callback) {
        String accountId = currentAccountId();
        if (accountId == null || chatRepository == null) return;
        LiveData<List<Models.Friend>> source = chatRepository.observeFriends(accountId);
        source.observeForever(new Observer<>() {
            private boolean handled;

            @Override
            public void onChanged(List<Models.Friend> friends) {
                if (handled) return;
                handled = true;
                source.removeObserver(this);
                if (!accountId.equals(currentAccountId())) return;
                callback.accept(friends == null ? List.of() : List.copyOf(friends));
            }
        });
    }

    private void showGroupCreationDialog(List<Models.Friend> friends, String initialTitle) {
        List<Models.Friend> cachedFriends = friends == null ? List.of() : List.copyOf(friends);
        LinearLayout form = Ui.column(this, 10);
        int padding = Ui.dp(this, 20);
        form.setPadding(padding, 0, padding, 0);
        EditText title = Ui.input(this, "Tên nhóm", InputType.TYPE_CLASS_TEXT);
        title.setText(initialTitle == null ? "" : initialTitle);
        form.addView(title, Ui.matchWidthWrap());
        boolean[] selected = new boolean[cachedFriends.size()];
        Button loadFriends = null;
        if (cachedFriends.isEmpty()) {
            form.addView(Ui.muted(this,
                    "Danh sách bạn bè chưa được lưu trên thiết bị. Bạn vẫn có thể mở màn này khi offline."),
                    Ui.matchWidthWrap());
            loadFriends = Ui.secondaryButton(this, "Tải danh sách bạn bè");
            form.addView(loadFriends, Ui.matchWidthWrap());
        }
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("Tạo nhóm (tối đa 9 bạn)")
                .setView(form)
                .setMultiChoiceItems(friendLabels(cachedFriends), selected,
                        (ignored, which, checked) -> selected[which] = checked)
                .setNegativeButton("Huỷ", null)
                .setPositiveButton("Tạo nhóm", null)
                .create();
        Button finalLoadFriends = loadFriends;
        dialog.setOnShowListener(ignored -> {
            Button create = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
            create.setOnClickListener(view -> {
                if (cachedFriends.isEmpty()) {
                    showToast("Cần tải danh sách bạn bè trước khi tạo nhóm.");
                    return;
                }
                List<UUID> members = new ArrayList<>();
                for (int index = 0; index < selected.length; index++) {
                    if (selected[index]) members.add(cachedFriends.get(index).userId);
                }
                String groupTitle = title.getText().toString().trim();
                if (groupTitle.isEmpty() || members.isEmpty()) {
                    showToast("Nhập tên nhóm và chọn ít nhất một thành viên.");
                    return;
                }
                if (members.size() > 9) {
                    showToast("Bản demo hỗ trợ tối đa 9 bạn cùng chủ nhóm.");
                    return;
                }
                create.setEnabled(false);
                api.createConversation("GROUP", groupTitle, members, new ApiClient.Callback<>() {
                    @Override
                    public void onSuccess(Models.Conversation conversation) {
                        dialog.dismiss();
                        refreshConversationCache();
                        showConversation(conversation);
                    }

                    @Override
                    public void onFailure(ApiClient.ApiFailure failure) {
                        create.setEnabled(true);
                        showFailureToast(failure);
                        handleAuthFailure(failure);
                    }
                });
            });
            if (finalLoadFriends != null) {
                finalLoadFriends.setOnClickListener(view -> {
                    if (!networkAvailable) {
                        showToast("Không có kết nối mạng.");
                        return;
                    }
                    finalLoadFriends.setEnabled(false);
                    api.friends(new ApiClient.Callback<>() {
                        @Override public void onSuccess(List<Models.Friend> loadedFriends) {
                            if (loadedFriends == null || loadedFriends.isEmpty()) {
                                finalLoadFriends.setEnabled(true);
                                showToast("Cần có bạn bè đã chấp nhận để tạo nhóm.");
                                return;
                            }
                            dialog.dismiss();
                            showGroupCreationDialog(loadedFriends, title.getText().toString());
                        }

                        @Override public void onFailure(ApiClient.ApiFailure failure) {
                            finalLoadFriends.setEnabled(true);
                            showFailureToast(failure);
                            handleAuthFailure(failure);
                        }
                    });
                });
            }
        });
        dialog.show();
    }

    private void showGroupManagement(Models.Conversation conversation) {
        new AlertDialog.Builder(this)
                .setTitle("Quản lý nhóm")
                .setItems(new CharSequence[] {"Thêm thành viên", "Xoá thành viên", "Xoá nhóm"}, (dialog, which) -> {
                    if (which == 0) {
                        chooseGroupMemberToAdd(conversation);
                    } else if (which == 1) {
                        chooseGroupMemberToRemove(conversation);
                    } else {
                        confirmCloseGroup(conversation);
                    }
                })
                .show();
    }

    private void chooseGroupMemberToAdd(Models.Conversation conversation) {
        observeCachedFriendsOnce(friends -> {
            if (friends.isEmpty()) {
                promptToLoadFriends("Thêm thành viên", loaded -> showGroupMemberAddPicker(conversation, loaded));
                return;
            }
            showGroupMemberAddPicker(conversation, friends);
        });
    }

    private void showGroupMemberAddPicker(Models.Conversation conversation, List<Models.Friend> friends) {
        List<Models.Friend> candidates = new ArrayList<>();
        for (Models.Friend friend : friends) {
            if (!conversation.memberUserIds.contains(friend.userId)) candidates.add(friend);
        }
        if (candidates.isEmpty()) {
            showToast("Không còn bạn bè nào để thêm.");
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("Thêm thành viên")
                .setItems(friendLabels(candidates), (dialog, which) -> api.addGroupMember(
                        conversation.id, candidates.get(which).userId, new ApiClient.Callback<>() {
                            @Override public void onSuccess(Models.Conversation updated) {
                                showToast("Đã thêm thành viên. Tin nhắn mới dùng khóa mới.");
                                refreshConversationCache();
                                showConversation(updated);
                            }

                            @Override public void onFailure(ApiClient.ApiFailure failure) {
                                showFailureToast(failure);
                                handleAuthFailure(failure);
                            }
                        }))
                .show();
    }

    private void promptToLoadFriends(String title, java.util.function.Consumer<List<Models.Friend>> onLoaded) {
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage("Danh sách bạn bè chưa được lưu trên thiết bị. Bạn có thể tiếp tục khi có mạng.")
                .setNegativeButton("Đóng", null)
                .setPositiveButton("Tải danh sách", null)
                .create();
        dialog.setOnShowListener(ignored -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            if (!networkAvailable) {
                showToast("Không có kết nối mạng.");
                return;
            }
            Button load = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
            load.setEnabled(false);
            api.friends(new ApiClient.Callback<>() {
                @Override public void onSuccess(List<Models.Friend> friends) {
                    if (friends == null || friends.isEmpty()) {
                        load.setEnabled(true);
                        showToast("Chưa có bạn bè đã chấp nhận.");
                        return;
                    }
                    dialog.dismiss();
                    onLoaded.accept(List.copyOf(friends));
                }

                @Override public void onFailure(ApiClient.ApiFailure failure) {
                    load.setEnabled(true);
                    showFailureToast(failure);
                    handleAuthFailure(failure);
                }
            });
        }));
        dialog.show();
    }

    private void chooseGroupMemberToRemove(Models.Conversation conversation) {
        observeCachedFriendsOnce(friends -> {
            LinkedHashMap<UUID, String> labels = new LinkedHashMap<>();
            for (UUID memberId : conversation.memberUserIds) {
                if (!memberId.equals(conversation.ownerUserId)) {
                    String name = conversation.memberDisplayNames.get(memberId);
                    labels.put(memberId, name == null || name.isBlank()
                            ? memberId.toString().substring(0, 8) : name);
                }
            }
            for (Models.Friend friend : friends) {
                if (labels.containsKey(friend.userId)) {
                    labels.put(friend.userId, friend.displayName + " (@" + friend.handle + ")");
                }
            }
            if (labels.isEmpty()) {
                showToast("Nhóm chưa có thành viên nào để xoá.");
                return;
            }
            List<UUID> ids = new ArrayList<>(labels.keySet());
            new AlertDialog.Builder(this)
                    .setTitle("Xoá thành viên")
                    .setItems(labels.values().toArray(new CharSequence[0]), (dialog, which) -> api.removeGroupMember(
                            conversation.id, ids.get(which), new ApiClient.Callback<>() {
                                @Override public void onSuccess(Models.Conversation updated) {
                                    showToast("Đã xoá thành viên. Tin nhắn mới dùng khóa mới.");
                                    refreshConversationCache();
                                    showConversation(updated);
                                }

                                @Override public void onFailure(ApiClient.ApiFailure failure) {
                                    showFailureToast(failure);
                                    handleAuthFailure(failure);
                                }
                            }))
                    .show();
        });
    }

    private void confirmCloseGroup(Models.Conversation conversation) {
        new AlertDialog.Builder(this)
                .setTitle("Xoá nhóm?")
                .setMessage("Nhóm sẽ đóng; không thành viên nào gửi được tin mới. Ciphertext cũ không bị giải mã hoặc xoá bởi thao tác này.")
                .setNegativeButton("Huỷ", null)
                .setPositiveButton("Xoá nhóm", (dialog, which) -> api.closeGroup(conversation.id, new ApiClient.Callback<>() {
                    @Override
                    public void onSuccess(Void ignored) {
                        showToast("Nhóm đã đóng.");
                        refreshConversationCache();
                        showHome(Tab.CHATS);
                    }

                    @Override
                    public void onFailure(ApiClient.ApiFailure failure) {
                        showFailureToast(failure);
                        handleAuthFailure(failure);
                    }
                }))
                .show();
    }

    private void friendActionThenRefresh(UUID userId, String action) {
        api.friendAction(userId, action, new ApiClient.Callback<>() {
            @Override
            public void onSuccess(Void ignored) {
                refreshFriendshipCache();
                if ("accept".equals(action)) {
                    refreshConversationCache();
                    showToast("Đã đồng ý kết bạn. Đang thiết lập khóa chat an toàn.");
                    startAcceptedFriendKeySetup(userId);
                }
                showHome(Tab.FRIENDS);
            }

            @Override
            public void onFailure(ApiClient.ApiFailure failure) {
                showFailureToast(failure);
                handleAuthFailure(failure);
            }
        });
    }

    private void startAcceptedFriendKeySetup(UUID friendId) {
        api.conversations(new ApiClient.Callback<>() {
            @Override
            public void onSuccess(List<Models.Conversation> conversations) {
                for (Models.Conversation conversation : conversations) {
                    if (!"DIRECT".equals(conversation.type) || !conversation.memberUserIds.contains(friendId)) continue;
                    conversationKeys.ensureCurrent(conversation, identity, new ConversationKeyManager.Callback() {
                        @Override
                        public void onSuccess(byte[] rootKey) {
                            java.util.Arrays.fill(rootKey, (byte) 0);
                        }

                        @Override
                        public void onFailure(ApiClient.ApiFailure failure) {
                            runOnUiThread(() -> showFailureToast(failure,
                                    "Chưa thiết lập được khóa. Sẽ tiếp tục khi mở lại cuộc trò chuyện."));
                        }
                    });
                    return;
                }
            }

            @Override
            public void onFailure(ApiClient.ApiFailure failure) {
                showFailureToast(failure);
                handleAuthFailure(failure);
            }
        });
    }

    private void confirmLogout() {
        new AlertDialog.Builder(this)
                .setTitle("Đăng xuất?")
                .setMessage("Đăng xuất khỏi điện thoại này. Tin nhắn đang chờ gửi được giữ lại trên thiết bị và chỉ tiếp tục khi đăng nhập lại đúng tài khoản.")
                .setNegativeButton("Huỷ", null)
                .setPositiveButton("Đăng xuất", (dialog, which) -> {
                    if (!networkAvailable) {
                        showToast("Đã đăng xuất khỏi thiết bị.");
                        clearLocalSession();
                        return;
                    }
                    api.logout(new ApiClient.Callback<>() {
                    @Override
                    public void onSuccess(Void ignored) {
                        showToast("Đã đăng xuất khỏi thiết bị.");
                        clearLocalSession();
                    }

                    @Override
                    public void onFailure(ApiClient.ApiFailure failure) {
                        // Local sign-out remains available even when server revocation cannot complete.
                        if (!"NO_NETWORK".equals(failure.code())
                                && !"NETWORK_OR_PROTOCOL_ERROR".equals(failure.code())) {
                            showToast("Đã đăng xuất tại đây; phiên trên máy chủ có thể vẫn còn hiệu lực.");
                        } else showToast("Đã đăng xuất khỏi thiết bị.");
                        clearLocalSession();
                    }
                    });
                })
                .show();
    }

    private void clearLocalSession() {
        String accountId = currentAccountId();
        homeConversationRows.clear();
        attachmentPreviewBitmaps.evictAll();
        imagePreviewDownloads.clear();
        imagePreviewFailures.clear();
        imagePreviewOfflineFailures.clear();
        imagePreviewServerFailures.clear();
        removeProfileDestinationObserver();
        removeHomeDataObservers();
        removeGlobalSearchCacheObservers();
        removeConversationMessagesObserver();
        if (accountId != null && !profileAvatarCache.clear(accountId)) {
            showToast("Không thể xoá ảnh đại diện đã lưu khỏi thiết bị.");
        }
        ownAvatarBitmap = null;
        ownAvatarBitmapAccountId = null;
        ownAvatarBitmapVersion = null;
        ownAvatarBitmapNeedsVersioning = false;
        if (accountId != null) {
            chatRepository.clearAccount(accountId, new ChatRepository.Callback<>() {
                @Override public void onSuccess(Void ignored) { }

                @Override public void onFailure(Exception failure) {
                    showToast("Không thể xoá dữ liệu đã lưu khỏi thiết bị.");
                }
            });
        }
        homeSyncAccountId = null;
        homeSyncAttemptFinished = false;
        homeSyncLastFailed = false;
        api.clearSession();
        session = null;
        profile = null;
        selectedConversation = null;
        cancelConversationHistorySearch();
        conversationHistoryContextMode = false;
        if (conversationSearchField != null) conversationSearchField.setText("");
        conversationSearchGeneration++;
        conversationSearchActive = false;
        conversationSearchHistoryLoading = false;
        conversationSearchHistoryLoaded = false;
        conversationSearchQuery = "";
        conversationMessages.clear();
        conversationSearchMessages.clear();
        chatSenderUsersByDevice.clear();
        conversationSearchField = null;
        conversationTitle = null;
        conversationSearchButton = null;
        chatStatus = null;
        messageColumn = null;
        conversationSearchScroll = null;
        conversationTimelineView = null;
        conversationTimelineAdapter = null;
        conversationComposer = null;
        realtime.close();
        realtime = new RealtimeSocket();
        showAuth(AuthScreen.LOGIN);
    }

    private void registerNetworkCallback() {
        if (networkCallbackRegistered) return;
        if (connectivityManager == null) {
            connectivityManager = getSystemService(ConnectivityManager.class);
        }
        if (connectivityManager == null) return;
        try {
            connectivityManager.registerDefaultNetworkCallback(networkCallback);
            networkCallbackRegistered = true;
            refreshActiveNetworkState();
        } catch (RuntimeException exception) {
            Log.w(AUTH_DIAGNOSTIC_TAG, "Network restoration monitoring is unavailable.");
        }
    }

    private void unregisterNetworkCallback() {
        if (!networkCallbackRegistered || connectivityManager == null) return;
        try {
            connectivityManager.unregisterNetworkCallback(networkCallback);
        } catch (IllegalArgumentException ignored) {
            // The callback may already have been removed by the system.
        }
        networkCallbackRegistered = false;
    }

    private void refreshNetworkState(Network network) {
        if (connectivityManager == null) return;
        applyNetworkState(connectivityManager.getNetworkCapabilities(network));
    }

    private void refreshActiveNetworkState() {
        if (connectivityManager == null) return;
        Network activeNetwork = connectivityManager.getActiveNetwork();
        applyNetworkState(activeNetwork == null
                ? null : connectivityManager.getNetworkCapabilities(activeNetwork));
    }

    private void applyNetworkState(NetworkCapabilities capabilities) {
        boolean available = capabilities != null
                && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
        if (networkAvailable == available) {
            if (!available && selectedConversation != null) {
                setChatStatus("○ Mất mạng · đang dùng tin nhắn đã lưu trên thiết bị");
            }
            return;
        }
        networkAvailable = available;
        if (!available) {
            realtimeConnected = false;
            if (selectedConversation != null) {
                setChatStatus("○ Mất mạng · đang dùng tin nhắn đã lưu trên thiết bị");
            }
            return;
        }
        retryUnavailableAttachmentPreviews();
        conversationOlderAttemptedBefore = 0;
        if (session != null && activityResumed) {
            syncCurrentAccount();
            connectRealtime();
            if (selectedConversation != null && !conversationHistoryContextMode) {
                loadMessages(selectedConversation, true);
            }
        }
        if (conversationSearchActive && !conversationSearchQuery.trim().isEmpty()) {
            scheduleConversationHistorySearch(conversationSearchQuery);
        }
    }

    private void retryUnavailableAttachmentPreviews() {
        if (!networkAvailable || (imagePreviewOfflineFailures.isEmpty()
                && imagePreviewServerFailures.isEmpty())) return;
        Set<UUID> retryIds = new HashSet<>(imagePreviewOfflineFailures);
        retryIds.addAll(imagePreviewServerFailures);
        imagePreviewFailures.removeAll(retryIds);
        imagePreviewOfflineFailures.clear();
        imagePreviewServerFailures.clear();
        if (conversationTimelineAdapter != null && selectedConversation != null) {
            conversationTimelineAdapter.notifyDataSetChanged();
        }
    }

    private void connectRealtime() {
        if (session == null || !networkAvailable) {
            realtimeConnected = false;
            if (selectedConversation != null) {
                setChatStatus("○ Mất mạng · đang dùng tin nhắn đã lưu trên thiết bị");
            }
            return;
        }
        realtime.connect(session, new RealtimeSocket.Listener() {
            @Override
            public void onConnected() {
                realtimeConnected = true;
                setChatStatus("● realtime đang hoạt động");
                syncCurrentAccount();
            }

            @Override
            public void onEvent(RealtimeSocket.Event event) {
                if (session != null) chatRepository.handleRealtimeEvent(session.userId().toString(), event);
            }

            @Override
            public void onDisconnected(String reason) {
                realtimeConnected = false;
                if (selectedConversation != null) {
                    setChatStatus("○ realtime tạm ngắt; app vẫn đồng bộ qua REST");
                }
            }
        });
    }

    private Collection<MessageCrypto.RecipientDevice> allMemberDevices(List<Models.RemoteDevice> remoteDevices) {
        trustStore.verifyAndPin(identity, remoteDevices);
        LinkedHashMap<UUID, MessageCrypto.RecipientDevice> result = new LinkedHashMap<>();
        for (Models.RemoteDevice remote : remoteDevices) {
            result.put(remote.deviceId, remote.toRecipientDevice());
        }
        result.putIfAbsent(identity.deviceId(), new MessageCrypto.RecipientDevice(identity.deviceId(), identity.agreementPublicKey()));
        return result.values();
    }

    private boolean isGroupOwner(Models.Conversation conversation) {
        return session != null && "GROUP".equals(conversation.type) && session.userId().equals(conversation.ownerUserId);
    }

    private CharSequence[] friendLabels(List<Models.Friend> friends) {
        CharSequence[] labels = new CharSequence[friends.size()];
        for (int index = 0; index < friends.size(); index++) {
            Models.Friend friend = friends.get(index);
            labels[index] = friend.displayName + " (@" + friend.handle + ")";
        }
        return labels;
    }

    private void setChatStatus(String status) {
        if (chatStatus != null) {
            boolean showStatus = status != null && (status.startsWith("Đang ")
                    || status.startsWith("Chưa ") || status.startsWith("Cần ")
                    || status.startsWith("○ Mất mạng"));
            String visibleStatus = status;
            if (!showStatus && !networkAvailable && selectedConversation != null) {
                visibleStatus = "○ Mất mạng · đang dùng tin nhắn đã lưu trên thiết bị";
                showStatus = true;
            }
            chatStatus.setText(showStatus ? visibleStatus : "");
            chatStatus.setVisibility(showStatus ? View.VISIBLE : View.GONE);
        }
    }

    private void hideScrollbars(View scrollableView) {
        scrollableView.setVerticalScrollBarEnabled(false);
        scrollableView.setHorizontalScrollBarEnabled(false);
    }

    private void showToast(String message) {
        if (message == null || message.isBlank() || isFinishing()) {
            return;
        }
        Toast.makeText(this, message.trim(), Toast.LENGTH_SHORT).show();
    }

    private void showFailureToast(ApiClient.ApiFailure failure) {
        showFailureToast(failure, "Không thể hoàn tất thao tác. Hãy thử lại.");
    }

    private void showFailureToast(ApiClient.ApiFailure failure, String fallback) {
        int status = failure.httpStatus();
        String message;
        if (failure.requiresSignIn()) {
            message = "Phiên đã hết hạn. Hãy đăng nhập lại.";
        } else if ("NO_NETWORK".equals(failure.code())) {
            message = "Không có kết nối mạng.";
        } else if (status == 0 && "NETWORK_OR_PROTOCOL_ERROR".equals(failure.code())) {
            message = "Không kết nối được máy chủ. Hãy thử lại.";
        } else if (status == 0) {
            message = "Không thể chuẩn bị yêu cầu. Hãy thử lại.";
        } else if (status == 403) {
            message = "Bạn không có quyền thực hiện thao tác này.";
        } else if (status == 404) {
            message = "Không tìm thấy dữ liệu cần thiết.";
        } else if (status == 429) {
            message = "Bạn thao tác quá nhanh. Hãy thử lại sau.";
        } else if (status >= 500) {
            message = "Máy chủ đang bận. Hãy thử lại sau.";
        } else {
            message = conciseFailureMessage(failure.getMessage(), fallback);
        }
        showToast(message);
    }

    private void showFailureToast(String message, String fallback) {
        showToast(conciseFailureMessage(message, fallback));
    }

    private String conciseFailureMessage(String message, String fallback) {
        if (message == null || message.isBlank()) {
            return fallback;
        }
        String value = message.trim();
        String lower = value.toLowerCase(java.util.Locale.ROOT);
        if (value.length() > 78
                || lower.contains("failed to")
                || lower.contains("connection refused")
                || lower.contains("timed out")
                || lower.contains("unknownhost")
                || lower.contains("exception")
                || lower.contains("http ")
                || lower.contains("java.")
                || lower.contains("ciphertext")
                || lower.contains("stack trace")) {
            return fallback;
        }
        return value;
    }

    private void handleAuthFailure(ApiClient.ApiFailure failure) {
        if (failure.requiresSignIn()) {
            clearLocalSession();
        }
    }

    private void setLoading(Button button, boolean loading, String label) {
        button.setEnabled(!loading);
        button.setText(label);
    }

    private MainActivity thisActivity() {
        return this;
    }

    private static final class AuthPasswordField {
        final EditText input;
        final FrameLayout container;

        AuthPasswordField(EditText input, FrameLayout container) {
            this.input = input;
            this.container = container;
        }
    }

    private enum AuthScreen { LOGIN, REGISTER, VERIFY_EMAIL, RESET }

    private enum ScreenDirection { FORWARD, BACK, NONE }

    private static final class ScreenSwap {
        final View outgoing;
        final ScreenDirection direction;
        final int generation;
        final boolean animate;

        ScreenSwap(View outgoing, ScreenDirection direction, int generation, boolean animate) {
            this.outgoing = outgoing;
            this.direction = direction;
            this.generation = generation;
            this.animate = animate;
        }
    }

    private enum Tab { CHATS, FRIENDS, PROFILE }

    private enum ProfileDestination {
        OVERVIEW,
        PERSONAL_INFO,
        EDIT_DISPLAY_NAME,
        EDIT_BIRTH_DATE,
        EDIT_GENDER,
        EDIT_BIO,
        UPDATE_PHONE,
        VERIFY_PHONE,
        ACCOUNT_SECURITY,
        CHANGE_PASSWORD,
        DEVICES,
        DEVICE_SESSIONS,
        DEVICE_SYNC
    }

    private enum ChatFilter { DIRECT, GROUP }

    private static final class DecryptedMessage {
        private final Models.WireMessage wire;
        private final String plaintext;
        private final boolean pending;
        private final String outboxState;
        private final boolean decryptionFailed;

        private DecryptedMessage(Models.WireMessage wire, String plaintext) {
            this(wire, plaintext, false, null, false);
        }

        private DecryptedMessage(Models.WireMessage wire, String plaintext, boolean pending, String outboxState) {
            this(wire, plaintext, pending, outboxState, false);
        }

        private DecryptedMessage(Models.WireMessage wire, String plaintext, boolean pending,
                String outboxState, boolean decryptionFailed) {
            this.wire = wire;
            this.plaintext = plaintext;
            this.pending = pending;
            this.outboxState = outboxState;
            this.decryptionFailed = decryptionFailed;
        }
    }

    private static final class TimelineRow {
        final String key;
        final DecryptedMessage message;
        final boolean dateHeader;
        final String emptyText;

        private TimelineRow(String key, DecryptedMessage message, boolean dateHeader, String emptyText) {
            this.key = key;
            this.message = message;
            this.dateHeader = dateHeader;
            this.emptyText = emptyText;
        }

        static TimelineRow date(DecryptedMessage message, String dateKey) {
            return new TimelineRow("date:" + dateKey, message, true, null);
        }

        static TimelineRow message(DecryptedMessage message) {
            return new TimelineRow("message:" + message.wire.clientMessageId, message, false, null);
        }

        static TimelineRow empty(String text) {
            return new TimelineRow("empty", null, false, text);
        }
    }

    private static final class AttachmentMeta {
        private final UUID attachmentId;
        private final String name;
        private final String mimeType;
        private final long originalSize;

        private AttachmentMeta(UUID attachmentId, String name, String mimeType, long originalSize) {
            this.attachmentId = attachmentId;
            this.name = name;
            this.mimeType = mimeType;
            this.originalSize = originalSize;
        }
    }

    private static final class Ui {
        private Ui() {
        }

        static int blendColors(int startColor, int endColor, float fraction) {
            float inverse = 1f - fraction;
            return Color.argb(
                    Math.round(Color.alpha(startColor) * inverse + Color.alpha(endColor) * fraction),
                    Math.round(Color.red(startColor) * inverse + Color.red(endColor) * fraction),
                    Math.round(Color.green(startColor) * inverse + Color.green(endColor) * fraction),
                    Math.round(Color.blue(startColor) * inverse + Color.blue(endColor) * fraction));
        }

        static int dp(Activity activity, int value) {
            return Math.round(value * activity.getResources().getDisplayMetrics().density);
        }

        static LinearLayout column(Activity activity, int spacingDp) {
            LinearLayout layout = new LinearLayout(activity);
            layout.setOrientation(LinearLayout.VERTICAL);
            if (spacingDp > 0) {
                layout.setDividerPadding(dp(activity, spacingDp));
            }
            return layout;
        }

        static LinearLayout row(Activity activity, int spacingDp) {
            LinearLayout layout = new LinearLayout(activity);
            layout.setOrientation(LinearLayout.HORIZONTAL);
            layout.setGravity(Gravity.CENTER_VERTICAL);
            return layout;
        }

        static LinearLayout card(Activity activity) {
            LinearLayout layout = column(activity, 0);
            layout.setBackgroundResource(R.drawable.bg_card);
            layout.setPadding(dp(activity, 16), dp(activity, 12), dp(activity, 16), dp(activity, 12));
            layout.setClickable(true);
            layout.setFocusable(true);
            return layout;
        }

        static LinearLayout authCard(Activity activity) {
            LinearLayout layout = column(activity, 0);
            layout.setBackgroundResource(R.drawable.bg_auth_card);
            layout.setPadding(dp(activity, 20), dp(activity, 20), dp(activity, 20), dp(activity, 20));
            layout.setElevation(dp(activity, 4));
            return layout;
        }

        static TextView title(Activity activity, String value) {
            TextView text = new TextView(activity);
            text.setText(value);
            text.setTextColor(activity.getColor(R.color.ink));
            text.setTextSize(28);
            text.setTypeface(android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL));
            return text;
        }

        static TextView titleSmall(Activity activity, String value) {
            TextView text = new TextView(activity);
            text.setText(value);
            text.setTextColor(activity.getColor(R.color.ink));
            text.setTextSize(20);
            text.setTypeface(android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL));
            return text;
        }

        static TextView sectionTitle(Activity activity, String value) {
            TextView text = titleSmall(activity, value);
            text.setTextSize(20);
            return text;
        }

        static TextView body(Activity activity, String value) {
            TextView text = new TextView(activity);
            text.setText(value);
            text.setTextColor(activity.getColor(R.color.ink));
            text.setTextSize(16);
            text.setLineSpacing(dp(activity, 4), 1f);
            return text;
        }

        static TextView muted(Activity activity, String value) {
            TextView text = body(activity, value);
            text.setTextColor(activity.getColor(R.color.muted_ink));
            text.setTextSize(12);
            return text;
        }

        static TextView fieldLabel(Activity activity, String value) {
            TextView text = muted(activity, value);
            text.setTextColor(activity.getColor(R.color.primary_dark));
            text.setTextSize(16);
            text.setTypeface(android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL));
            return text;
        }

        static TextView eyebrow(Activity activity, String value) {
            TextView text = muted(activity, value);
            text.setTextColor(activity.getColor(R.color.primary));
            text.setTextSize(12);
            text.setTypeface(android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL));
            return text;
        }

        static TextView status(Activity activity, String value) {
            TextView text = muted(activity, value);
            text.setTextColor(activity.getColor(R.color.primary));
            return text;
        }

        static TextView avatar(Activity activity, String initials) {
            TextView text = new TextView(activity);
            text.setText(initials);
            text.setTextColor(activity.getColor(R.color.primary_dark));
            text.setTextSize(12);
            text.setGravity(Gravity.CENTER);
            text.setBackgroundResource(R.drawable.bg_soft);
            text.setMinWidth(dp(activity, 44));
            text.setMinHeight(dp(activity, 44));
            return text;
        }

        static ImageView avatarImage(Activity activity) {
            ImageView image = new ImageView(activity);
            image.setScaleType(ImageView.ScaleType.CENTER_CROP);
            image.setBackgroundResource(R.drawable.bg_soft);
            image.setClipToOutline(true);
            image.setContentDescription("Ảnh đại diện");
            return image;
        }

        static ImageView authLogo(Activity activity) {
            ImageView image = new ImageView(activity);
            image.setImageResource(R.drawable.ic_auth_logo);
            image.setScaleType(ImageView.ScaleType.FIT_CENTER);
            image.setContentDescription("Biểu tượng Chat App");
            return image;
        }

        static EditText input(Activity activity, String hint, int inputType) {
            EditText input = new EditText(activity);
            input.setHint(hint);
            input.setTextColor(activity.getColor(R.color.ink));
            input.setHintTextColor(activity.getColor(R.color.muted_ink));
            input.setTextSize(16);
            input.setInputType(inputType);
            input.setTypeface(android.graphics.Typeface.create(
                    "sans-serif", android.graphics.Typeface.NORMAL));
            input.setBackgroundResource(R.drawable.bg_input);
            input.setPadding(dp(activity, 16), dp(activity, 8), dp(activity, 16), dp(activity, 8));
            return input;
        }

        static EditText authInput(Activity activity, String hint, int inputType) {
            EditText input = input(activity, hint, inputType);
            input.setBackgroundResource(R.drawable.bg_auth_input);
            input.setBackgroundTintList(null);
            input.setMinHeight(dp(activity, 56));
            input.setPadding(dp(activity, 16), dp(activity, 8), dp(activity, 16), dp(activity, 8));
            input.setTextSize(16);
            input.setTypeface(android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL));
            input.setFocusable(true);
            input.setFocusableInTouchMode(true);
            input.setShowSoftInputOnFocus(true);
            input.setOnFocusChangeListener((view, hasFocus) -> {
                if (hasFocus) {
                    requestSoftKeyboard(activity, input);
                }
            });

            int touchSlop = ViewConfiguration.get(activity).getScaledTouchSlop();
            float[] touchStart = new float[2];
            boolean[] tapCandidate = {false};
            input.setOnTouchListener((view, event) -> {
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN -> {
                        touchStart[0] = event.getX();
                        touchStart[1] = event.getY();
                        tapCandidate[0] = true;
                    }
                    case MotionEvent.ACTION_MOVE -> {
                        if (Math.hypot(event.getX() - touchStart[0], event.getY() - touchStart[1]) > touchSlop) {
                            tapCandidate[0] = false;
                        }
                    }
                    case MotionEvent.ACTION_UP -> {
                        boolean tapped = tapCandidate[0]
                                && Math.hypot(event.getX() - touchStart[0], event.getY() - touchStart[1]) <= touchSlop;
                        tapCandidate[0] = false;
                        if (tapped) {
                            requestSoftKeyboard(activity, input);
                        }
                    }
                    case MotionEvent.ACTION_CANCEL -> tapCandidate[0] = false;
                }
                return false;
            });
            return input;
        }

        private static void requestSoftKeyboard(Activity activity, EditText input) {
            input.post(() -> {
                if (!input.isShown() || !input.isEnabled()) {
                    return;
                }
                if (!input.hasFocus()) {
                    input.requestFocus();
                }
                if (!input.hasFocus()) {
                    return;
                }
                InputMethodManager inputMethodManager =
                        (InputMethodManager) activity.getSystemService(Context.INPUT_METHOD_SERVICE);
                if (inputMethodManager != null) {
                    inputMethodManager.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT);
                }
            });
        }

        static Button primaryButton(Activity activity, String label) {
            Button button = baseButton(activity, label);
            button.setTextColor(activity.getColor(R.color.on_primary));
            button.setBackgroundResource(R.drawable.bg_primary);
            return button;
        }

        static Button authPrimaryButton(Activity activity, String label) {
            Button button = baseButton(activity, label);
            button.setTextColor(activity.getColor(R.color.on_primary));
            button.setTextSize(20);
            button.setMinHeight(dp(activity, 64));
            button.setTypeface(android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL));
            button.setBackgroundResource(R.drawable.bg_auth_primary);
            return button;
        }

        static Button secondaryButton(Activity activity, String label) {
            Button button = baseButton(activity, label);
            button.setTextColor(activity.getColor(R.color.primary_dark));
            button.setBackgroundResource(R.drawable.bg_button_secondary);
            return button;
        }

        static Button compactButton(Activity activity, String label) {
            Button button = secondaryButton(activity, label);
            button.setTextSize(12);
            button.setPadding(dp(activity, 12), dp(activity, 4), dp(activity, 12), dp(activity, 4));
            return button;
        }

        static Button textButton(Activity activity, String label) {
            Button button = baseButton(activity, label);
            button.setTextColor(activity.getColor(R.color.primary));
            button.setBackgroundColor(Color.TRANSPARENT);
            button.setPadding(dp(activity, 4), dp(activity, 4), dp(activity, 4), dp(activity, 4));
            return button;
        }

        static Button authLinkButton(Activity activity, String label) {
            Button button = baseButton(activity, label);
            button.setMinEms(0);
            button.setMinWidth(0);
            button.setMinimumWidth(0);
            button.setTextColor(activity.getColor(R.color.primary));
            button.setTextSize(16);
            button.setTypeface(android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL));
            button.setPaintFlags(button.getPaintFlags() | android.graphics.Paint.UNDERLINE_TEXT_FLAG);
            button.setPadding(0, dp(activity, 4), 0, dp(activity, 4));
            button.setBackgroundResource(R.drawable.bg_auth_link);
            return button;
        }

        static Button tabButton(Activity activity, String label, boolean active) {
            Button button = active ? secondaryButton(activity, label) : textButton(activity, label);
            button.setTextSize(12);
            return button;
        }

        static RadioButton chatFilterButton(Activity activity, String label) {
            RadioButton button = new RadioButton(activity);
            button.setText(label);
            button.setTextSize(16);
            button.setTypeface(android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL));
            button.setGravity(Gravity.CENTER);
            button.setButtonDrawable(null);
            button.setAllCaps(false);
            button.setPadding(dp(activity, 8), 0, dp(activity, 8), 0);
            button.setMinHeight(dp(activity, 48));
            button.setBackgroundResource(android.R.color.transparent);
            return button;
        }

        static LinearLayout bottomNavItem(Activity activity, String label, int iconResource, boolean selected) {
            LinearLayout item = column(activity, 2);
            item.setGravity(Gravity.CENTER);
            item.setPadding(0, dp(activity, 4), 0, dp(activity, 4));
            item.setClickable(true);
            item.setFocusable(true);
            item.setSelected(selected);
            item.setContentDescription(label + (selected ? ", đang chọn" : ""));

            android.util.TypedValue selectableBackground = new android.util.TypedValue();
            if (activity.getTheme().resolveAttribute(android.R.attr.selectableItemBackground,
                    selectableBackground, true)) {
                item.setBackgroundResource(selectableBackground.resourceId);
            }

            ImageView icon = new ImageView(activity);
            icon.setImageResource(iconResource);
            icon.setColorFilter(activity.getColor(selected ? R.color.chat_accent : R.color.muted_ink));
            icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            TextView text = new TextView(activity);
            text.setText(label);
            text.setTextSize(12);
            text.setTextColor(activity.getColor(selected ? R.color.chat_accent : R.color.muted_ink));
            text.setTypeface(android.graphics.Typeface.create(
                    "sans-serif", android.graphics.Typeface.NORMAL));
            text.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            item.addView(icon, new LinearLayout.LayoutParams(dp(activity, 24), dp(activity, 24)));
            item.addView(text, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
            return item;
        }

        private static Button baseButton(Activity activity, String label) {
            Button button = new Button(activity);
            button.setText(label);
            button.setTransformationMethod(null);
            button.setTypeface(android.graphics.Typeface.create(
                    "sans-serif", android.graphics.Typeface.NORMAL));
            button.setTextSize(16);
            button.setMinHeight(dp(activity, 44));
            button.setGravity(Gravity.CENTER);
            return button;
        }

        static LinearLayout.LayoutParams match() {
            return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        }

        static LinearLayout.LayoutParams matchWidthWrap() {
            return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        }

        static LinearLayout.LayoutParams wrap() {
            return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        }

        static LinearLayout.LayoutParams marginTop(Activity activity, LinearLayout.LayoutParams params, int topDp) {
            params.topMargin = dp(activity, topDp);
            return params;
        }
    }
}
