package com.chatapp.android;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.Context;
import android.content.ContentValues;
import android.content.Intent;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.ImageDecoder;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.InsetDrawable;
import android.media.MediaMetadataRetriever;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Bundle;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.IBinder;
import android.os.PersistableBundle;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextWatcher;
import android.text.style.ForegroundColorSpan;
import android.text.method.HideReturnsTransformationMethod;
import android.text.method.PasswordTransformationMethod;
import android.util.Log;
import android.util.LruCache;
import android.view.Gravity;
import android.view.KeyEvent;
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
import android.widget.ProgressBar;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.RelativeLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import androidx.lifecycle.LiveData;
import androidx.lifecycle.Observer;
import com.chatapp.android.call.DirectCallController;
import com.chatapp.android.call.IncomingCallNotification;
import com.chatapp.android.crypto.DeviceIdentityManager;
import com.chatapp.android.crypto.AccountIdentityManager;
import com.chatapp.android.crypto.AttachmentCrypto;
import com.chatapp.android.data.local.AttachmentUploadEntity;
import com.chatapp.android.crypto.DeviceSwitchKeyTransfer;
import com.chatapp.android.crypto.DeviceTrustStore;
import com.chatapp.android.crypto.ConversationKeyManager;
import com.chatapp.android.crypto.GroupMemberAdditionManager;
import com.chatapp.android.crypto.MessageCrypto;
import com.chatapp.android.data.ChatRepository;
import com.chatapp.android.data.ConversationHistorySearch;
import com.chatapp.android.data.MessageReactionClient;
import com.chatapp.android.data.local.MessageOutboxEntity;
import com.chatapp.android.model.MessageContext;
import com.chatapp.android.model.Models;
import com.chatapp.android.model.Session;
import com.chatapp.android.notifications.PushTokenRegistrar;
import com.chatapp.android.network.ApiClient;
import com.chatapp.android.realtime.RealtimeSocket;
import com.chatapp.android.storage.AttachmentDownloader;
import com.chatapp.android.storage.AttachmentTransfer;
import com.chatapp.android.storage.ForwardAttachmentSource;
import com.chatapp.android.storage.VerifiedVideoSource;
import com.chatapp.android.storage.VideoAttachmentCache;
import com.chatapp.android.storage.VideoPosters;
import com.chatapp.android.storage.AvatarImageProcessor;
import com.chatapp.android.storage.PeerAvatarCache;
import com.chatapp.android.storage.ProfileAvatarCache;
import com.chatapp.android.storage.SecureSessionStore;
import com.chatapp.android.storage.PendingRegistrationStore;
import com.chatapp.android.storage.ConversationKeyStore;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.WriterException;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel;
import com.google.zxing.integration.android.IntentIntegrator;
import com.google.zxing.integration.android.IntentResult;
import java.io.File;
import java.security.GeneralSecurityException;
import java.text.Normalizer;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.EnumMap;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;
import java.util.function.Predicate;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Single-activity local-demo client. The screen is intentionally implemented with platform
 * widgets so it remains easy to open, inspect and demo in a stock Android emulator.
 */
@SuppressLint("SetTextI18n") // This coursework build intentionally ships Vietnamese-only UI copy.
public final class MainActivity extends Activity {
    private static final String AUTH_DIAGNOSTIC_TAG = "ChatAppAuth";
    private static final String MESSAGE_RECALLED_TEXT = "Tin nhắn đã được thu hồi";
    private static final String GLOBAL_SEARCH_REMOTE_TAG = "global_search_remote";
    private static final long GLOBAL_SEARCH_DEBOUNCE_MS = 500L;
    private static final int MAX_GROUP_MEMBERS = 100;
    private static final int MAX_GROUP_INVITEES = MAX_GROUP_MEMBERS - 1;
    private static final int UNREAD_BADGE_MAX_COUNT = 99;
    private static final String GROUP_LIMIT_MESSAGE = "Nhóm chỉ cho phép tối đa " + MAX_GROUP_MEMBERS + " thành viên";
    private static final int PICK_FILE = 201;
    private static final int PICK_CHAT_MEDIA = 202;
    private static final int TAKE_PHOTO = 203;
    private static final int CAMERA_PERMISSION = 204;
    private static final int PICK_AVATAR = 205;
    private static final int PUSH_PERMISSION = 206;
    public static final String EXTRA_NOTIFICATION_CONVERSATION_ID = "notification_conversation_id";
    private static final int IME_CONTENT_GAP_DP = 16;
    private static final int KEY_SETUP_LOADING_PADDING_DP = 16;
    private static final long DEVICE_SWITCH_SOURCE_NOTICE_MS = 30_000L;
    private static final long DEVICE_SWITCH_SOURCE_WAIT_LIMIT_MS = 5 * 60_000L;
    private static final long DEVICE_SWITCH_BACKGROUND_POLL_MS = 15_000L;
    private static final int KEY_SETUP_SPINNER_SIZE_DP = 128;
    private static final int KEY_SETUP_SPINNER_LABEL_GAP_DP = 32;
    private static final long SCREEN_TRANSITION_DURATION_MS = 240L;
    private static final long PASSWORD_RESET_RESEND_COOLDOWN_MS = 60_000L;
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
    private Tab groupCreationReturnTab;
    private Runnable pendingGroupMemberSearch;
    private boolean groupCreationRequestInFlight;
    private boolean groupAdditionRequestInFlight;
    private Models.Conversation groupAdditionReturnConversation;
    private Models.Conversation groupMembersReturnConversation;
    private SecureSessionStore sessionStore;
    private PendingRegistrationStore pendingRegistrationStore;
    private DeviceIdentityManager identities;
    private AccountIdentityManager accountIdentities;
    private DeviceTrustStore trustStore;
    private ApiClient api;
    private AttachmentTransfer attachmentTransfer;
    private AttachmentDownloader attachmentDownloader;
    private VideoAttachmentCache videoAttachmentCache;
    private ConversationKeyStore conversationKeyStore;
    private ConversationKeyManager conversationKeys;
    private DirectCallController directCalls;
    private MessageReactionClient messageReactionClient;
    private GroupMemberAdditionManager groupMemberAdditionManager;
    private ChatRepository chatRepository;
    private ProfileAvatarCache profileAvatarCache;
    private PeerAvatarCache peerAvatarCache;
    private RealtimeSocket realtime;
    private final ExecutorService cryptoIo = Executors.newSingleThreadExecutor();
    private final ExecutorService imagePreviewIo = Executors.newSingleThreadExecutor();
    private final ExecutorService videoCacheIo = Executors.newSingleThreadExecutor();

    private record AttachmentPreview(Bitmap bitmap, long durationMs, Models.AttachmentReference verifiedVideo) {
        AttachmentPreview(Bitmap bitmap, long durationMs) {
            this(bitmap, durationMs, null);
        }
    }

    private record LegacyVideoKey(UUID conversationId, UUID userId, UUID deviceId,
            Models.AttachmentReference reference) { }

    private record VideoPreviewPlayback(VideoAttachmentDialog dialog, BooleanSupplier stillShowing,
            Consumer<String> reportFailure) { }

    private static final class LegacyVideoDownload {
        VideoPreviewPlayback playback;
        int percent;
    }

    private static final class MediaSave {
        final Session owner;
        final UUID conversationId;
        final UUID messageId;
        int percent;

        MediaSave(Session owner, UUID conversationId, UUID messageId) {
            this.owner = owner;
            this.conversationId = conversationId;
            this.messageId = messageId;
        }
    }

    private final Map<LegacyVideoKey, LegacyVideoDownload> legacyVideoDownloads = new HashMap<>();
    private final Set<UUID> attachmentDownloadsInFlight = new HashSet<>();
    private final Map<UUID, MediaSave> mediaSaves = new HashMap<>();
    private final Map<UUID, Runnable> savedVideoActions = new HashMap<>();
    private final LruCache<UUID, AttachmentPreview> attachmentPreviews = new LruCache<>(
            Math.max(2048, (int) (Runtime.getRuntime().maxMemory() / 1024 / 16))) {
        @Override
        protected int sizeOf(UUID key, AttachmentPreview preview) {
            int proofBytes = preview.verifiedVideo() == null ? 0 : preview.verifiedVideo().chunkSha256().size() * 96;
            return Math.max(1, (preview.bitmap().getByteCount() + proofBytes) / 1024);
        }
    };
    private final LruCache<String, Bitmap> peerAvatarBitmaps = new LruCache<String, Bitmap>(
            Math.max(512, (int) (Runtime.getRuntime().maxMemory() / 1024 / 32))) {
        @Override
        protected int sizeOf(String key, Bitmap bitmap) {
            return Math.max(1, bitmap.getByteCount() / 1024);
        }
    };
    private final Map<String, String> peerAvatarEtags = new LinkedHashMap<>();
    private final Map<String, Long> peerAvatarLastRefresh = new LinkedHashMap<>();
    private final Set<String> peerAvatarRequests = new HashSet<>();
    private final Set<UUID> attachmentPreviewDownloads = new HashSet<>();
    private final Set<UUID> attachmentPreviewFailures = new HashSet<>();
    private final Set<UUID> attachmentPreviewOfflineFailures = new HashSet<>();
    private final Set<UUID> attachmentPreviewServerFailures = new HashSet<>();
    private UUID videoThumbnailInFlight;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private ConnectivityManager connectivityManager;
    private boolean networkCallbackRegistered;
    private boolean networkAvailable;
    private boolean activityResumed;
    private boolean activityStopped;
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
    private final Set<UUID> syncingPendingDevices = new HashSet<>();
    private Models.PendingDeviceSync selectedPendingDeviceSync;
    private final Set<String> refreshedStaleOutboxKeys = new HashSet<>();
    private String deviceSwitchToken;
    private String deviceSwitchAccountId;
    private Models.DeviceSwitchManifest deviceSwitchManifest;
    private boolean deviceSwitchStatusInFlight;
    private boolean deviceSwitchWorkStarted;
    private int deviceSwitchHistoryRetries;
    private boolean deviceSwitchRetryRequired;
    private Button deviceSwitchScanButton;
    private Bitmap deviceSwitchQrBitmap;
    private Models.DeviceSwitchStatus deviceSwitchStatus;
    private boolean deviceSwitchAccountKeyConfirmed;
    private ApiClient.DeviceSwitchQrChallenge sourceQrChallenge;
    private DeviceSwitchKeyTransfer.QrOffer sourceQrOffer;
    private boolean sourceQrStartInFlight;
    private boolean sourceQrPollInFlight;
    private boolean sourceQrTransferInFlight;
    private boolean sourceQrTransferCompleted;
    private long sourceQrFinalizationStartedAt;
    private boolean sourceQrFinalizationNoticeShown;
    private boolean sourceQrWaitingInBackground;
    private int sourceQrRetryCount;
    private UUID sourceQrTargetRequestId;
    private ProfileDestination sourceQrReturnDestination = ProfileDestination.OVERVIEW;
    private TextView sourceQrProgressLabel;
    private String scannedDeviceSwitchQr;
    private boolean deviceSwitchQrFetchInFlight;
    private final Runnable sourceQrPoll = this::pollSourceDeviceSwitchQr;
    private final Runnable deviceSwitchQrEnvelopePoll = this::pollDeviceSwitchQrEnvelope;
    private final Runnable deviceSwitchPoll = new Runnable() {
        @Override public void run() {
            if (deviceSwitchToken == null || isFinishing() || isDestroyed()) return;
            checkDeviceSwitchStatus();
        }
    };
    private DeviceIdentityManager.DeviceIdentity identity;
    private Session session;
    private String pendingNotificationConversationId;
    private boolean notificationConversationLoadInFlight;
    private interface AccountKeyRegistrationCallback {
        void onComplete(Exception failure);
    }
    private Models.Profile profile;
    private ProfileDestination avatarReturnDestination = ProfileDestination.OVERVIEW;
    private ProfileDestination phoneUpdateReturnDestination = ProfileDestination.PERSONAL_INFO;
    private final java.util.ArrayDeque<ProfileDestination> profileDestinationHistory = new java.util.ArrayDeque<>();
    private Bitmap ownAvatarBitmap;
    private String ownAvatarBitmapAccountId;
    private String ownAvatarBitmapVersion;
    private boolean ownAvatarBitmapNeedsVersioning;
    private boolean avatarUploadInProgress;
    private Models.Conversation selectedConversation;
    private UUID pendingDirectConversationId;
    private Models.Friend pendingDirectFriend;
    private boolean pendingDirectCreationInProgress;
    private boolean groupLeaveRequestInFlight;
    private View conversationAttachButton;
    private View conversationImageButton;
    private View conversationSendButton;
    private ProfileDestination profileDestination;
    private LiveData<Models.Profile> profileDestinationSource;
    private Observer<Models.Profile> profileDestinationObserver;
    private AuthScreen authScreen;
    private EditText globalSearchField;
    private TextView chatStatus;
    private ListView conversationSearchResults;
    private android.widget.BaseAdapter conversationSearchAdapter;
    private ListView conversationTimelineView;
    private ConversationTimelineAdapter conversationTimelineAdapter;
    private final List<TimelineRow> conversationTimelineRows = new ArrayList<>();
    private View conversationComposer;
    private EmojiPickerView conversationEmojiPicker;
    private View conversationCallActions;
    private EditText conversationMessageInput;
    private LinearLayout replyPreview;
    private MessageContext replyContext;
    private UUID replyTargetMessageId;
    private ReplyJump replyJump;
    private Dialog messageActionsDialog;
    private Dialog forwardPickerDialog;
    private ForwardBatch visibleForwardBatch;
    private UUID messageActionsTarget;
    private ImageAttachmentDialog imageAttachmentDialog;
    private VideoAttachmentDialog videoAttachmentDialog;
    private ChatGalleryTarget chatGalleryTarget;
    private final Map<UUID, String> recalledMessages = new LinkedHashMap<>();
    private final Set<UUID> pendingMessageRecalls = new HashSet<>();
    private LiveData<List<Models.MessageRecall>> conversationRecallsSource;
    private Observer<List<Models.MessageRecall>> conversationRecallsObserver;
    private static final int REACTION_TEXT_SIZE_SP = 12;
    private static final int QUICK_REACTION_SIZE_DP = 48;
    private static final int QUICK_REACTION_CIRCLE_SIZE_DP = 22;

    private record ReactionSlot(UUID userId, UUID operationId) { }

    private final Map<UUID, Map<ReactionSlot, MessageReactionClient.Reaction>> messageReactions = new LinkedHashMap<>();
    private final Map<UUID, Boolean> messageReactionReads = new LinkedHashMap<>();
    private final Set<UUID> pendingReactionRefreshes = new HashSet<>();
    private final Map<UUID, ArrayDeque<Integer>> pendingMessageReactions = new LinkedHashMap<>();
    private final List<DecryptedMessage> conversationMessages = new ArrayList<>();
    private final List<DecryptedMessage> pendingConversationMessages = new ArrayList<>();
    private final List<ConversationHistorySearch.Match> conversationSearchMessages = new ArrayList<>();
    private EditText conversationSearchField;
    private TextView conversationTitle;
    private ImageButton conversationSearchButton;
    private boolean conversationSearchActive;
    private boolean conversationHistoryContextMode;
    private boolean conversationReadinessErrorNotified;
    private boolean conversationInitialScrollPending;
    private volatile int conversationViewGeneration;
    private int conversationSearchGeneration;
    private long recentConversationSyncGeneration;
    private String conversationSearchQuery = "";
    private ConversationHistorySearch conversationHistorySearch;
    private Runnable pendingConversationSearch;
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
    private LiveData<List<AttachmentUploadEntity>> conversationAttachmentUploadsSource;
    private Observer<List<AttachmentUploadEntity>> conversationAttachmentUploadsObserver;
    private List<AttachmentUploadEntity> conversationAttachmentUploads = List.of();
    private final Map<String, AttachmentUploadUi> activeAttachmentUploads = new HashMap<>();
    private final Set<String> checkedInterruptedUploads = new HashSet<>();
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
        final HomeListAvatar marker;
        final TextView title;
        final TextView preview;
        final ImageView muteIndicator;
        final TextView unreadBadge;
        String previewMessageKey;
        String resolvedPreviewMessageKey;
        long previewSequence;
        long previewGeneration;
        boolean previewRequestPending;

        HomeConversationRowBinding(LinearLayout row, HomeListAvatar marker, TextView title, TextView preview,
                ImageView muteIndicator, TextView unreadBadge) {
            this.row = row;
            this.marker = marker;
            this.title = title;
            this.preview = preview;
            this.muteIndicator = muteIndicator;
            this.unreadBadge = unreadBadge;
        }
    }
    private final Map<String, HomeConversationRowBinding> homeConversationRows = new LinkedHashMap<>();
    private final Map<String, HomeConversationRowBinding> globalSearchConversationRows = new LinkedHashMap<>();
    private final Set<String> globalSearchSentFriendRequests = new HashSet<>();
    private final Set<String> globalSearchPendingFriendRequests = new HashSet<>();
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
    private long lastQueuedReadSequence;
    private int lastRenderedPendingCount;
    private Uri pendingCameraUri;
    private String pendingEmailVerification;
    private UUID pendingRegistrationId;
    private boolean registrationSetupInFlight;
    private boolean registrationOtpInFlight;
    private String loginTotpChallengeToken;
    private String loginDeviceApprovalNoticeText;
    private String setupTotpSecret;
    private String setupTotpProvisioningUri;
    private String passwordResetEmail;
    private String passwordResetCode;
    private ApiClient.PasswordChangeChallenge passwordChangeChallenge;
    private boolean passwordChangeVerified;
    private boolean passwordChangeStartInFlight;
    private boolean passwordChangeSubmitInFlight;
    private String passwordResetResendEmail;
    private long passwordResetResendDeadlineEpochMillis;
    private Runnable passwordResetResendCountdown;
    private int passwordResetRequestGeneration;
    private boolean realtimeConnected;
    private long realtimeConnectionGeneration;
    private int realtimeReconnectAttempt;
    private boolean realtimeReconnectScheduled;
    private final Runnable realtimeConnectionStableTask = () -> realtimeReconnectAttempt = 0;
    private final Runnable realtimeReconnectTask = () -> {
        realtimeReconnectScheduled = false;
        if (session == null || !networkAvailable || !activityResumed || isFinishing() || isDestroyed()) return;
        connectRealtime();
    };
    private ChatFilter chatFilter = ChatFilter.DIRECT;
    private String globalUserSearchQuery = "";
    private int userSearchRequestGeneration;
    private Runnable pendingUserSearch;
    private Runnable refreshOpenSearchProfile;
    private HomeListAvatar searchProfileDialogAvatar;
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
            boolean keyboardVisible = insets.isVisible(WindowInsets.Type.ime());
            int bottomInset = keyboardVisible
                    ? insets.getInsets(WindowInsets.Type.ime()).bottom + Ui.dp(this, IME_CONTENT_GAP_DP)
                    : insets.getInsets(safeInsetTypes).bottom;
            view.setPadding(view.getPaddingLeft(), safeTop, view.getPaddingRight(), bottomInset);
            if (conversationEmojiPicker != null) conversationEmojiPicker.updateImeVisibility(keyboardVisible);
            return insets;
        });
        root.requestApplyInsets();
        root.setFocusableInTouchMode(true);
        root.requestFocus();
        sessionStore = new SecureSessionStore(this);
        pendingRegistrationStore = new PendingRegistrationStore(this);
        identities = new DeviceIdentityManager(this);
        accountIdentities = new AccountIdentityManager(this);
        trustStore = new DeviceTrustStore(this);
        conversationKeyStore = new ConversationKeyStore(this);
        api = new ApiClient(this, sessionStore);
        chatRepository = new ChatRepository(this, api);
        profileAvatarCache = new ProfileAvatarCache(this);
        peerAvatarCache = new PeerAvatarCache(this);
        conversationKeys = new ConversationKeyManager(this, api, identities, accountIdentities, trustStore, conversationKeyStore);
        directCalls = new DirectCallController(this, api, conversationKeys, this::showToast, (failure, fallback) -> {
            showFailureToast(failure, fallback);
            handleAuthFailure(failure);
        }, (account, conversationId) -> {
            if (!account.equals(currentAccountId())) return;
            refreshConversationCache();
            chatRepository.syncConversation(account, conversationId, null);
        }, (peer, name) -> {
            HomeListAvatar avatar = homeListAvatar(name);
            avatar.fallback.setTextSize(42);
            bindPeerAvatar(avatar, peer, name);
            return avatar;
        });
        messageReactionClient = new MessageReactionClient(api, conversationKeys, cryptoIo);
        groupMemberAdditionManager = new GroupMemberAdditionManager(
                api, conversationKeys, identities, trustStore, cryptoIo);
        attachmentTransfer = new AttachmentTransfer(this, api, conversationKeys);
        attachmentDownloader = new AttachmentDownloader(this, api, conversationKeys);
        videoAttachmentCache = VideoAttachmentCache.get(this);
        realtime = new RealtimeSocket();
        if (savedInstanceState != null && savedInstanceState.getString(CAMERA_URI_STATE) != null) {
            pendingCameraUri = Uri.parse(savedInstanceState.getString(CAMERA_URI_STATE));
        }
        if (savedInstanceState != null) {
            pendingEmailVerification = savedInstanceState.getString(PENDING_EMAIL_VERIFICATION_STATE);
        }

        try {
            session = api.currentSessionOrNull();
            if (session != null) {
                identity = identities.getOrCreate();
                if (!session.deviceId().equals(identity.deviceId())) {
                    api.clearSession();
                    session = null;
                }
            }
        } catch (Exception exception) {
            showFatalKeyError();
            return;
        }
        if (session == null) {
            PendingRegistrationStore.Pending pending = pendingRegistrationStore.read();
            if (pending == null) {
                showAuth(AuthScreen.LOGIN);
            } else {
                pendingEmailVerification = pending.email;
                pendingRegistrationId = pending.registrationId;
                showAuth(pending.setupToken == null ? AuthScreen.VERIFY_EMAIL : AuthScreen.REGISTRATION_SETUP);
            }
        } else {
            showHome(Tab.CHATS);
        }
        receiveNotificationIntent(getIntent());
    }

    @Override
    protected void onStart() {
        super.onStart();
        activityStopped = false;
        registerNetworkCallback();
        ensureNotificationPermissionAndRegisterToken();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        receiveNotificationIntent(intent);
    }

    private void ensureNotificationPermissionAndRegisterToken() {
        if (session == null || !PushTokenRegistrar.firebaseAvailable(this)) return;
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU
                || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) {
            PushTokenRegistrar.registerCurrentToken(this);
            return;
        }
        android.content.SharedPreferences preferences = getSharedPreferences("chatapp_notification_setup", MODE_PRIVATE);
        if (preferences.getBoolean("permission_requested", false)) return;
        preferences.edit().putBoolean("permission_requested", true).apply();
        requestPermissions(new String[] {Manifest.permission.POST_NOTIFICATIONS}, PUSH_PERMISSION);
    }

    private void receiveNotificationIntent(Intent intent) {
        if (intent == null) return;
        String conversationId = intent.getStringExtra(EXTRA_NOTIFICATION_CONVERSATION_ID);
        if (conversationId == null || conversationId.isBlank()) return;
        try {
            UUID.fromString(conversationId);
            pendingNotificationConversationId = conversationId;
            openPendingNotificationConversation();
        } catch (IllegalArgumentException invalidId) {
            pendingNotificationConversationId = null;
        }
    }

    private void openPendingNotificationConversation() {
        if (session == null || pendingNotificationConversationId == null || notificationConversationLoadInFlight) return;
        UUID requestedId;
        try {
            requestedId = UUID.fromString(pendingNotificationConversationId);
        } catch (IllegalArgumentException invalidId) {
            pendingNotificationConversationId = null;
            return;
        }
        notificationConversationLoadInFlight = true;
        api.conversations(new ApiClient.Callback<>() {
            @Override public void onSuccess(List<Models.Conversation> conversations) {
                notificationConversationLoadInFlight = false;
                if (pendingNotificationConversationId == null) return;
                if (!pendingNotificationConversationId.equals(requestedId.toString())) {
                    openPendingNotificationConversation();
                    return;
                }
                Models.Conversation target = null;
                for (Models.Conversation conversation : conversations) {
                    if (requestedId.equals(conversation.id)) {
                        target = conversation;
                        break;
                    }
                }
                pendingNotificationConversationId = null;
                if (target != null) {
                    showHome(Tab.CHATS);
                    showConversation(target);
                }
            }

            @Override public void onFailure(ApiClient.ApiFailure failure) {
                notificationConversationLoadInFlight = false;
                if (failure.requiresSignIn()) handleAuthFailure(failure);
                if (pendingNotificationConversationId != null
                        && !pendingNotificationConversationId.equals(requestedId.toString())) {
                    openPendingNotificationConversation();
                }
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        activityResumed = true;
        IncomingCallNotification.setForeground(this, true);
        directCalls.foreground(session, identity, realtimeConnected);
        if (session != null) {
            openPendingNotificationConversation();
            Session resumedSession = session;
            refreshBoundPeerAvatarViews(null, true);
            ensureAccountEcdhKeyRegistered(resumedSession, failure -> {
                if (failure != null) {
                    Log.w(AUTH_DIAGNOSTIC_TAG, "ACCOUNT_ECDH_KEY_RESUME_REGISTRATION_FAILED"
                            + " failureType=" + failure.getClass().getName());
                }
            });
            connectRealtime();
            syncCurrentAccount();
            refreshConversationReactions();
            if (sourceQrOffer != null && (sourceQrWaitingInBackground
                    || profileDestination == ProfileDestination.DEVICE_SYNC_QR
                    || profileDestination == ProfileDestination.DEVICE_SYNC_PROGRESS)) {
                mainHandler.removeCallbacks(sourceQrPoll);
                mainHandler.post(sourceQrPoll);
            }
        } else if (deviceSwitchToken != null) {
            mainHandler.removeCallbacks(deviceSwitchPoll);
            mainHandler.post(deviceSwitchPoll);
            if (scannedDeviceSwitchQr != null) {
                mainHandler.removeCallbacks(deviceSwitchQrEnvelopePoll);
                mainHandler.post(deviceSwitchQrEnvelopePoll);
            }
        }
        retryUnavailableAttachmentPreviews();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) markVisibleConversationRead();
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent event) {
        int action = event.getActionMasked();
        boolean dismissAfterDispatch = false;
        View focusedAtTouchDown = outsideTapFocusedView;
        IBinder windowTokenAtTouchDown = outsideTapWindowToken;

        if (action == MotionEvent.ACTION_DOWN) {
            clearReplyJump();
            outsideTapCandidate = false;
            outsideTapFocusedView = null;
            outsideTapWindowToken = null;
            View focused = getCurrentFocus();
            boolean authInputScreen = authScreen == AuthScreen.LOGIN || authScreen == AuthScreen.LOGIN_TOTP
                    || authScreen == AuthScreen.REGISTER
                    || authScreen == AuthScreen.RESET || authScreen == AuthScreen.VERIFY_EMAIL
                    || authScreen == AuthScreen.RESET_OTP || authScreen == AuthScreen.RESET_PASSWORD;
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

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_DOWN) clearReplyJump();
        return super.dispatchKeyEvent(event);
    }

    @Override
    public boolean dispatchGenericMotionEvent(MotionEvent event) {
        if (event.getActionMasked() == MotionEvent.ACTION_SCROLL) clearReplyJump();
        return super.dispatchGenericMotionEvent(event);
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
        clearReplyJump();
        activityResumed = false;
        realtimeConnected = false;
        realtimeConnectionGeneration++;
        cancelRealtimeReconnect();
        mainHandler.removeCallbacks(deviceSwitchPoll);
        mainHandler.removeCallbacks(sourceQrPoll);
        mainHandler.removeCallbacks(deviceSwitchQrEnvelopePoll);
        super.onPause();
    }

    @Override
    protected void onStop() {
        activityStopped = true;
        attachmentTransfer.cancelAll();
        activeAttachmentUploads.clear();
        renderConversationTimeline();
        directCalls.background();
        IncomingCallNotification.setForeground(this, false);
        dismissImageAttachment();
        dismissVideoAttachment();
        unregisterNetworkCallback();
        super.onStop();
    }

    @SuppressLint("GestureBackNavigation")
    @Override
    @SuppressWarnings("deprecation") // Activity's Back callback remains the compatible API for minSdk 31.
    public void onBackPressed() {
        clearReplyJump();
        if (session == null && authScreen == AuthScreen.VERIFY_EMAIL && registrationOtpInFlight) {
            showToast("Đang xác thực email. Hãy đợi.");
            return;
        }
        if (session == null && authScreen == AuthScreen.REGISTRATION_SETUP) {
            showToast("Hãy hoàn tất thiết lập khóa thiết bị.");
            return;
        }
        if (authScreen == AuthScreen.DEVICE_SWITCH_COMPLETE && session != null) {
            enterDeviceSwitchHome();
            return;
        }
        if (session == null && deviceSwitchToken != null) {
            cancelDeviceSwitch();
            return;
        }
        if (session != null && authScreen == AuthScreen.CHANGE_PASSWORD_NEW) {
            if (passwordChangeSubmitInFlight) {
                showToast("Vui lòng chờ đổi mật khẩu.");
            } else {
                clearPasswordChangeChallenge(true);
                authScreen = null;
                returnToProfileDestination(ProfileDestination.ACCOUNT_SECURITY);
            }
            return;
        }
        if ("group-creation".equals(currentScreenIdentity)) {
            leaveGroupCreationScreen();
            return;
        }
        if ("group-add-members".equals(currentScreenIdentity)) {
            leaveGroupMemberAdditionScreen();
            return;
        }
        if ("group-members".equals(currentScreenIdentity)) {
            leaveGroupMembersScreen();
            return;
        }
        if (selectedConversation != null) {
            if (conversationSearchActive) {
                closeConversationSearch();
                return;
            }
            if (closeConversationEmojiPicker()) return;
            showHome(Tab.CHATS, ScreenDirection.BACK);
            return;
        }
        if (profileDestination != null) {
            navigateBackFromProfileDestination();
            return;
        }
        if (session == null && authScreen == AuthScreen.RESET_OTP) {
            showAuth(AuthScreen.RESET, ScreenDirection.BACK);
            return;
        }
        if (session == null && authScreen == AuthScreen.RESET_PASSWORD) {
            showAuth(AuthScreen.RESET_OTP, ScreenDirection.BACK);
            return;
        }
        if (session == null && authScreen == AuthScreen.LOGIN_TOTP) {
            loginTotpChallengeToken = null;
            showAuth(AuthScreen.LOGIN, ScreenDirection.BACK);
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
        directCalls.stop();
        pendingMessageReactions.clear();
        unregisterNetworkCallback();
        realtimeConnectionGeneration++;
        cancelRealtimeReconnect();
        mainHandler.removeCallbacks(deviceSwitchPoll);
        clearSourceDeviceSwitchQr(!sourceQrWaitingInBackground);
        cancelPasswordResetResendCountdown();
        removeGlobalSearchCacheObservers();
        screenTransitionGeneration++;
        cancelHomeTabTransition();
        cancelConversationHistorySearch();
        conversationMessages.clear();
        conversationSearchMessages.clear();
        homeConversationRows.clear();
        clearAttachmentPreviews();
        removeHomeDataObservers();
        removeConversationMessagesObserver();
        selectedConversation = null;
        if (screenTransitionAnimator != null) {
            screenTransitionAnimator.removeAllListeners();
            screenTransitionAnimator.cancel();
            screenTransitionAnimator = null;
        }
        cryptoIo.shutdownNow();
        // Let already queued decodes remove their private temporary files.
        imagePreviewIo.shutdown();
        videoCacheIo.shutdownNow();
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
        if (authScreen == AuthScreen.LOGIN_TOTP && screen != AuthScreen.LOGIN_TOTP) {
            loginTotpChallengeToken = null;
        }
        cancelPasswordResetResendCountdown();
        passwordResetRequestGeneration++;
        if (screen == AuthScreen.LOGIN || screen == AuthScreen.REGISTER) {
            clearPasswordResetState();
        }
        if (screen != AuthScreen.LOGIN && screen != AuthScreen.LOGIN_TOTP) {
            loginDeviceApprovalNoticeText = null;
        }
        homeConversationRows.clear();
        globalSearchConversationRows.clear();
        ScreenSwap swap = beginScreenSwap("auth:" + screen.name(), direction);
        userSearchRequestGeneration++;
        if (pendingUserSearch != null) {
            mainHandler.removeCallbacks(pendingUserSearch);
            pendingUserSearch = null;
        }
        globalSearchField = null;
        profileDestination = null;
        authScreen = screen;
        if (screen != AuthScreen.DEVICE_SWITCH_WAITING) deviceSwitchScanButton = null;
        selectedConversation = null;
        ScrollView scroll = new ScrollView(this);
        hideScrollbars(scroll);
        scroll.setFillViewport(true);
        scroll.setClipToPadding(false);
        LinearLayout content = Ui.column(this, 0);
        scroll.addView(content, Ui.matchWidthWrap());

        content.setGravity(Gravity.CENTER_HORIZONTAL);
        if (screen == AuthScreen.DEVICE_SWITCH_WAITING || screen == AuthScreen.DEVICE_SWITCH_PROGRESS
                || screen == AuthScreen.REGISTRATION_SETUP) {
            int inset = Ui.dp(this, screen == AuthScreen.DEVICE_SWITCH_WAITING ? 20 : KEY_SETUP_LOADING_PADDING_DP);
            content.setPadding(inset, inset, inset, inset);
        } else {
            content.setPadding(Ui.dp(this, 28), Ui.dp(this, 64), Ui.dp(this, 28), Ui.dp(this, 24));
        }
        if (screen == AuthScreen.REGISTRATION_SETUP) {
            content.setGravity(Gravity.CENTER);
            showRegistrationSetup(content);
        } else if (screen == AuthScreen.DEVICE_SWITCH_PROGRESS) {
            showDeviceSwitchLoading(content, "Đang thiết lập khóa thiết bị");
        } else if (screen == AuthScreen.LOGIN) {
            showAuthHeader(content, "Đăng nhập", 0);
            showLoginForm(content);
        } else if (screen == AuthScreen.REGISTER) {
            showAuthHeader(content, "Đăng ký", 0);
            showRegisterForm(content);
        } else if (screen == AuthScreen.RESET) {
            showAuthHeader(content, "Quên mật khẩu", 0);
            showResetForm(content);
        } else if (screen == AuthScreen.RESET_OTP) {
            showAuthHeader(content, "Nhập OTP", 0);
            showPasswordResetOtpForm(content);
        } else if (screen == AuthScreen.RESET_PASSWORD || screen == AuthScreen.CHANGE_PASSWORD_NEW) {
            showAuthHeader(content, "Đặt lại mật khẩu mới", 0);
            showPasswordResetPasswordForm(content);
        } else if (screen == AuthScreen.LOGIN_TOTP) {
            showAuthHeader(content, "Xác minh đăng nhập", 0);
            showLoginTotpForm(content);
        } else if (screen == AuthScreen.DEVICE_SWITCH_WAITING) {
            showAuthHeader(content, "Chuyển đổi thiết bị", 0);
            showDeviceSwitchWaiting(content);
        } else if (screen == AuthScreen.DEVICE_SWITCH_COMPLETE) {
            showAuthHeader(content, "Chuyển đổi hoàn tất", 0);
            showDeviceSwitchComplete(content);
        } else {
            showAuthHeader(content, "Xác thực email", 0);
            showEmailVerificationForm(content);
        }
        root.addView(scroll, Ui.match());
        finishScreenSwap(swap);
    }

    private void showAuthHeader(LinearLayout content, String title, int titleTopSpacingDp) {
        ImageView logo = Ui.authLogo(this);
        content.addView(logo, new LinearLayout.LayoutParams(Ui.dp(this, 128), Ui.dp(this, 128)));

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
        if (loginDeviceApprovalNoticeText == null) {
            deviceApprovalNotice.setVisibility(View.GONE);
        } else {
            deviceApprovalNotice.setText(loginDeviceApprovalNoticeText);
        }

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
            PendingRegistrationStore.Pending pending = pendingRegistrationStore.read();
            if (pending != null && pending.email.equalsIgnoreCase(identifierValue)) {
                pendingEmailVerification = pending.email;
                pendingRegistrationId = pending.registrationId;
                showAuth(pending.setupToken == null ? AuthScreen.VERIFY_EMAIL : AuthScreen.REGISTRATION_SETUP);
                return;
            }
            try {
                identity = identities.getOrCreateForAccount(identifierValue);
            } catch (GeneralSecurityException exception) {
                showToast("Không thể chuẩn bị xác minh thiết bị.");
                return;
            }
            setLoading(signIn, true, "Đang đăng nhập…");
            submitLoginAttempt(identifierValue, passwordValue, signIn, deviceApprovalNotice, true);
        });
        register.setOnClickListener(view -> showAuth(AuthScreen.REGISTER));
        reset.setOnClickListener(view -> showAuth(AuthScreen.RESET));
    }

    private void submitLoginAttempt(
            String identifierValue,
            String passwordValue,
            Button signIn,
            TextView deviceApprovalNotice,
            boolean allowIdentityRetry) {
        DeviceIdentityManager.LoginProof proof;
        try {
            proof = identities.createLoginProof(identity.deviceId());
        } catch (GeneralSecurityException exception) {
            setLoading(signIn, false, "Đăng nhập");
            showToast("Không thể xác minh thiết bị này. Hãy thử lại.");
            return;
        }
        api.login(identifierValue, passwordValue, identity, identities.defaultDeviceLabel(), proof,
                new ApiClient.Callback<>() {
                @Override
                public void onSuccess(ApiClient.LoginResult result) {
                    if (result.requiresTotp()) {
                        setLoading(signIn, false, "Đăng nhập");
                        loginTotpChallengeToken = result.challengeToken();
                        showAuth(AuthScreen.LOGIN_TOTP);
                    } else if (result.requiresDeviceSwitch()) {
                        beginDeviceSwitch(result.deviceSwitchToken());
                    } else {
                        finishSignIn(result.session(), signIn);
                    }
                }

                @Override
                public void onFailure(ApiClient.ApiFailure failure) {
                    if ("DEVICE_IDENTITY_CONFLICT".equals(failure.code()) && allowIdentityRetry) {
                        try {
                            identity = identities.createFreshForAccount(identifierValue);
                            submitLoginAttempt(identifierValue, passwordValue, signIn, deviceApprovalNotice, false);
                        } catch (GeneralSecurityException exception) {
                            setLoading(signIn, false, "Đăng nhập");
                            showToast("Không thể làm mới xác minh thiết bị.");
                        }
                        return;
                    }
                    setLoading(signIn, false, "Đăng nhập");
                    if ("EMAIL_VERIFICATION_REQUIRED".equals(failure.code()) && identifierValue.contains("@")) {
                        pendingEmailVerification = identifierValue;
                        pendingRegistrationId = null;
                        showAuth(AuthScreen.VERIFY_EMAIL);
                    } else if ("DEVICE_SYNC_APPROVAL_REQUIRED".equals(failure.code())) {
                        loginDeviceApprovalNoticeText = "Thiết bị này đang chờ một thiết bị bạn đã đăng nhập duyệt đồng bộ khóa. "
                                + "Hãy mở tab Hồ sơ trên thiết bị cũ để chấp nhận hoặc từ chối yêu cầu. "
                                + "Sau khi đồng ý, đăng nhập lại tại đây.";
                        deviceApprovalNotice.setText(loginDeviceApprovalNoticeText);
                        deviceApprovalNotice.setVisibility(View.VISIBLE);
                        showToast("Thiết bị mới đang chờ xác nhận đồng bộ.");
                    } else if ("INVALID_CREDENTIALS".equals(failure.code())) {
                        showToast("Thông tin đăng nhập hoặc xác minh thiết bị chưa đúng.");
                    } else if ("DEVICE_IDENTITY_CONFLICT".equals(failure.code())) {
                        showToast("Không thể xác minh thiết bị. Hãy thử lại.");
                    } else {
                        showFailureToast(failure);
                    }
                }
            });
    }

    private void showLoginTotpForm(LinearLayout content) {
        if (loginTotpChallengeToken == null || loginTotpChallengeToken.isBlank()) {
            showToast("Phiên xác minh đã hết. Hãy đăng nhập lại.");
            showAuth(AuthScreen.LOGIN, ScreenDirection.BACK);
            return;
        }
        TextView instructions = Ui.body(this, "Nhập mã 6 số trong ứng dụng xác thực.");
        instructions.setGravity(Gravity.CENTER_HORIZONTAL);
        content.addView(instructions, Ui.marginTop(this, Ui.matchWidthWrap(), 28));

        FrameLayout totpField = new FrameLayout(this);
        EditText code = createEmailOtpCodeInput(totpField);
        code.setContentDescription("Mã xác thực gồm 6 chữ số");
        content.addView(totpField, Ui.marginTop(this, Ui.matchWidthWrap(), 24));

        Button confirm = Ui.authPrimaryButton(this, "Xác minh");
        confirm.setMinHeight(Ui.dp(this, 56));
        content.addView(confirm, Ui.marginTop(this, Ui.matchWidthWrap(), 20));
        Button back = Ui.authLinkButton(this, "Quay lại đăng nhập");
        content.addView(back, Ui.wrap());

        confirm.setOnClickListener(view -> {
            String token = loginTotpChallengeToken;
            if (token == null) return;
            String entered = code.getText().toString().trim();
            if (!entered.matches("[0-9]{6}")) {
                showToast("Nhập mã xác thực gồm 6 chữ số.");
                return;
            }
            setLoading(confirm, true, "Đang xác minh…");
            ApiClient.Callback<ApiClient.LoginResult> callback = new ApiClient.Callback<>() {
                @Override
                public void onSuccess(ApiClient.LoginResult result) {
                    if (authScreen != AuthScreen.LOGIN_TOTP || !token.equals(loginTotpChallengeToken)) return;
                    loginTotpChallengeToken = null;
                    if (result.requiresDeviceSwitch()) {
                        beginDeviceSwitch(result.deviceSwitchToken());
                    } else {
                        finishSignIn(result.session(), confirm);
                    }
                }

                @Override
                public void onFailure(ApiClient.ApiFailure failure) {
                    if (authScreen != AuthScreen.LOGIN_TOTP || !token.equals(loginTotpChallengeToken)) return;
                    setLoading(confirm, false, "Xác minh");
                    if ("TOTP_CODE_INVALID".equals(failure.code())) {
                        showToast("Mã chưa đúng hoặc đã hết hạn. Hãy thử mã mới nhất.");
                    } else {
                        showFailureToast(failure);
                    }
                }
            };
            api.verifyLoginTotp(token, entered, callback);
        });
        back.setOnClickListener(view -> {
            loginTotpChallengeToken = null;
            showAuth(AuthScreen.LOGIN, ScreenDirection.BACK);
        });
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
            if (emailValue.length() > 254 || !android.util.Patterns.EMAIL_ADDRESS.matcher(emailValue).matches()) {
                showToast("Email không hợp lệ.");
                return;
            }
            if (nameValue.length() > 80) {
                showToast("Tên hiển thị tối đa 80 ký tự.");
                return;
            }
            if (passwordValue.length() < 12) {
                showToast("Mật khẩu cần ít nhất 12 ký tự.");
                return;
            }
            if (passwordValue.length() > 128) {
                showToast("Mật khẩu tối đa 128 ký tự.");
                return;
            }
            if (!passwordValue.equals(confirmation.getText().toString())) {
                showToast("Hai mật khẩu chưa giống nhau.");
                return;
            }
            setLoading(register, true, "Đang tạo tài khoản…");
            api.startRegistration(emailValue, handleValue, nameValue, passwordValue,
                    new ApiClient.Callback<>() {
                        @Override
                        public void onSuccess(ApiClient.RegistrationStarted pending) {
                            if (isFinishing() || isDestroyed() || authScreen != AuthScreen.REGISTER) return;
                            setLoading(register, false, "Tạo tài khoản");
                            try {
                                pendingRegistrationStore.savePending(pending.email(), pending.registrationId());
                            } catch (GeneralSecurityException exception) {
                                showToast("Không thể lưu thông tin đăng ký. Hãy thử lại.");
                                return;
                            }
                            pendingEmailVerification = pending.email();
                            pendingRegistrationId = pending.registrationId();
                            showAuth(AuthScreen.VERIFY_EMAIL);
                        }

                        @Override
                        public void onFailure(ApiClient.ApiFailure failure) {
                            if (isFinishing() || isDestroyed() || authScreen != AuthScreen.REGISTER) return;
                            setLoading(register, false, "Tạo tài khoản");
                            if ("RESOURCE_ALREADY_EXISTS".equals(failure.code())) {
                                showToast("Email hoặc tên người dùng đã được sử dụng.");
                                return;
                            }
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
            if (pendingRegistrationId != null) {
                UUID verifyingId = pendingRegistrationId;
                registrationOtpInFlight = true;
                resend.setEnabled(false);
                back.setEnabled(false);
                api.confirmRegistration(verifyingId, value, new ApiClient.Callback<>() {
                    @Override public void onSuccess(ApiClient.RegistrationSetup setup) {
                        registrationOtpInFlight = false;
                        if (isFinishing() || isDestroyed()) return;
                        try {
                            pendingRegistrationStore.saveSetup(verifyingId, setup.userId(), setup.setupToken());
                        } catch (GeneralSecurityException exception) {
                            setLoading(verify, false, "Xác thực email");
                            resend.setEnabled(true);
                            back.setEnabled(true);
                            showToast("Không thể lưu thiết lập. Hãy thử lại.");
                            return;
                        }
                        showAuth(AuthScreen.REGISTRATION_SETUP);
                    }

                    @Override public void onFailure(ApiClient.ApiFailure failure) {
                        registrationOtpInFlight = false;
                        if (isFinishing() || isDestroyed()) return;
                        setLoading(verify, false, "Xác thực email");
                        resend.setEnabled(true);
                        back.setEnabled(true);
                        if ("EMAIL_ALREADY_REGISTERED".equals(failure.code())
                                || "RESOURCE_ALREADY_EXISTS".equals(failure.code())) {
                            pendingRegistrationStore.clear();
                            pendingRegistrationId = null;
                            pendingEmailVerification = null;
                            showAuth(AuthScreen.REGISTER);
                            showToast("Email hoặc tên người dùng đã được sử dụng.");
                            return;
                        }
                        showFailureToast(failure);
                    }
                });
                return;
            }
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
            ApiClient.Callback<Void> callback = new ApiClient.Callback<>() {
                @Override
                public void onSuccess(Void ignored) {
                    setLoading(resend, false, "Gửi lại mã email");
                    showToast("Nếu đang chờ xác thực, mã đã được gửi.");
                }

                @Override
                public void onFailure(ApiClient.ApiFailure failure) {
                    setLoading(resend, false, "Gửi lại mã email");
                    if ("REGISTRATION_NOT_FOUND".equals(failure.code())) {
                        PendingRegistrationStore.Pending pending = pendingRegistrationStore.read();
                        boolean verified = pending != null && pending.verified;
                        pendingRegistrationStore.clear();
                        pendingRegistrationId = null;
                        pendingEmailVerification = null;
                        showAuth(verified ? AuthScreen.LOGIN : AuthScreen.REGISTER);
                        showToast(verified ? "Hãy đăng nhập để tiếp tục." : "Đăng ký đã hết hạn. Hãy đăng ký lại.");
                        return;
                    }
                    showFailureToast(failure);
                }
            };
            if (pendingRegistrationId != null) api.resendRegistration(pendingRegistrationId, callback);
            else api.resendEmailVerification(pendingEmailVerification, callback);
        });
        back.setOnClickListener(view -> showAuth(AuthScreen.LOGIN));
    }

    private void showRegistrationSetup(LinearLayout content) {
        ImageView spinner = new ImageView(this);
        spinner.setImageResource(R.drawable.anim_registration_spinner);
        spinner.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        spinner.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View view) { }
            @Override public void onViewDetachedFromWindow(View view) {
                if (spinner.getDrawable() instanceof android.graphics.drawable.Animatable animated) animated.stop();
            }
        });
        LinearLayout.LayoutParams spinnerParams = new LinearLayout.LayoutParams(
                Ui.dp(this, KEY_SETUP_SPINNER_SIZE_DP), Ui.dp(this, KEY_SETUP_SPINNER_SIZE_DP));
        spinnerParams.gravity = Gravity.CENTER_HORIZONTAL;
        content.addView(spinner, spinnerParams);
        if (spinner.getDrawable() instanceof android.graphics.drawable.Animatable animated) animated.start();

        TextView label = keySetupLoadingLabel("Đang thiết lập khoá thiết bị");
        content.addView(label, Ui.marginTop(this, Ui.matchWidthWrap(), KEY_SETUP_SPINNER_LABEL_GAP_DP));

        Button retry = Ui.authPrimaryButton(this, "Thử lại");
        retry.setVisibility(View.GONE);
        LinearLayout.LayoutParams retryParams = new LinearLayout.LayoutParams(Ui.dp(this, 160), Ui.dp(this, 48));
        retryParams.gravity = Gravity.CENTER_HORIZONTAL;
        retryParams.topMargin = Ui.dp(this, 24);
        content.addView(retry, retryParams);
        retry.setOnClickListener(view -> beginRegistrationDeviceSetup(retry, label, spinner));
        root.postOnAnimation(() -> root.postOnAnimation(() -> beginRegistrationDeviceSetup(retry, label, spinner)));
    }

    private TextView showDeviceSwitchLoading(LinearLayout content, String description) {
        content.setGravity(Gravity.CENTER);
        ImageView spinner = new ImageView(this);
        spinner.setImageResource(R.drawable.anim_registration_spinner);
        spinner.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        spinner.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View view) { }
            @Override public void onViewDetachedFromWindow(View view) {
                if (spinner.getDrawable() instanceof android.graphics.drawable.Animatable animated) animated.stop();
            }
        });
        LinearLayout.LayoutParams spinnerParams = new LinearLayout.LayoutParams(
                Ui.dp(this, KEY_SETUP_SPINNER_SIZE_DP), Ui.dp(this, KEY_SETUP_SPINNER_SIZE_DP));
        spinnerParams.gravity = Gravity.CENTER_HORIZONTAL;
        content.addView(spinner, spinnerParams);
        if (spinner.getDrawable() instanceof android.graphics.drawable.Animatable animated) animated.start();
        TextView label = keySetupLoadingLabel(description);
        content.addView(label, Ui.marginTop(this, Ui.matchWidthWrap(), KEY_SETUP_SPINNER_LABEL_GAP_DP));
        return label;
    }

    private TextView keySetupLoadingLabel(String description) {
        TextView label = Ui.body(this, description);
        label.setTextColor(Color.rgb(64, 64, 64));
        label.setTextSize(16);
        label.setGravity(Gravity.CENTER);
        label.setLineSpacing(Ui.dp(this, 4), 1f);
        label.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        return label;
    }

    private void beginRegistrationDeviceSetup(Button retry, TextView label, ImageView spinner) {
        if (registrationSetupInFlight || isFinishing() || isDestroyed()
                || authScreen != AuthScreen.REGISTRATION_SETUP) return;
        PendingRegistrationStore.Pending pending = pendingRegistrationStore.read();
        if (pending == null || pending.setupToken == null || pending.userId == null) {
            showAuth(AuthScreen.VERIFY_EMAIL);
            return;
        }
        registrationSetupInFlight = true;
        retry.setVisibility(View.GONE);
        label.setText("Đang thiết lập khoá thiết bị");
        if (spinner.getDrawable() instanceof android.graphics.drawable.Animatable animated) animated.start();
        cryptoIo.execute(() -> {
            try {
                DeviceIdentityManager.DeviceIdentity created =
                        identities.getOrCreateForRegistration(pending.email, pending.registrationId);
                mainHandler.post(() -> {
                    if (!isRegistrationSetupCurrent(pending)) return;
                    identity = created;
                    api.completeRegistrationDevice(pending.setupToken, created, identities.defaultDeviceLabel(),
                            new ApiClient.Callback<>() {
                                @Override public void onSuccess(Void ignored) {
                                    if (!isRegistrationSetupCurrent(pending)) return;
                                    registrationSetupInFlight = false;
                                    pendingRegistrationStore.clear();
                                    pendingRegistrationId = null;
                                    pendingEmailVerification = null;
                                    showAuth(AuthScreen.LOGIN);
                                    showToast("Email đã xác thực. Hãy đăng nhập.");
                                }

                                @Override public void onFailure(ApiClient.ApiFailure failure) {
                                    if (!isRegistrationSetupCurrent(pending)) return;
                                    registrationSetupInFlight = false;
                                    if ("REGISTRATION_SETUP_EXPIRED".equals(failure.code())) {
                                        pendingRegistrationStore.clearSetup();
                                        showAuth(AuthScreen.VERIFY_EMAIL);
                                        showToast("Phiên thiết lập đã hết. Hãy xác thực lại.");
                                        return;
                                    }
                                    retry.setVisibility(View.VISIBLE);
                                    label.setText("Thiết lập khóa chưa hoàn tất");
                                    if (spinner.getDrawable() instanceof android.graphics.drawable.Animatable animated) animated.stop();
                                    if (failure.httpStatus() >= 400 && failure.httpStatus() < 500
                                            && failure.httpStatus() != 429) {
                                        showToast("Không thể thiết lập khóa. Hãy thử lại.");
                                    } else {
                                        showFailureToast(failure, "Không thể thiết lập khóa. Hãy thử lại.");
                                    }
                                }
                            });
                });
            } catch (Exception exception) {
                mainHandler.post(() -> {
                    if (!isRegistrationSetupCurrent(pending)) return;
                    registrationSetupInFlight = false;
                    retry.setVisibility(View.VISIBLE);
                    label.setText("Thiết lập khóa chưa hoàn tất");
                    if (spinner.getDrawable() instanceof android.graphics.drawable.Animatable animated) animated.stop();
                    showToast("Không thể tạo khóa thiết bị. Hãy thử lại.");
                });
            }
        });
    }

    private boolean isRegistrationSetupCurrent(PendingRegistrationStore.Pending expected) {
        if (isFinishing() || isDestroyed() || authScreen != AuthScreen.REGISTRATION_SETUP) return false;
        PendingRegistrationStore.Pending current = pendingRegistrationStore.read();
        return current != null && current.registrationId.equals(expected.registrationId)
                && java.util.Objects.equals(current.setupToken, expected.setupToken);
    }

    private EditText createEmailOtpCodeInput(FrameLayout field) {
        final int codeLength = 6;
        LinearLayout cells = Ui.row(this, 0);
        cells.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        cells.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        TextView[] digits = new TextView[codeLength];
        FrameLayout[] cellFrames = new FrameLayout[codeLength];
        View[] carets = new View[codeLength];

        for (int index = 0; index < codeLength; index++) {
            FrameLayout cell = new FrameLayout(this);
            TextView digit = new TextView(this);
            digit.setGravity(Gravity.CENTER);
            digit.setTextColor(getColor(R.color.ink));
            digit.setTextSize(16);
            digit.setTypeface(android.graphics.Typeface.create(
                    "sans-serif", android.graphics.Typeface.NORMAL));
            digit.setBackgroundResource(R.drawable.bg_auth_otp_cell);

            cell.addView(digit, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            View caret = new View(this);
            caret.setBackgroundColor(getColor(R.color.primary));
            caret.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            caret.setVisibility(View.GONE);
            cell.addView(caret, new FrameLayout.LayoutParams(
                    Ui.dp(this, 2), Ui.dp(this, 24), Gravity.LEFT | Gravity.CENTER_VERTICAL));

            LinearLayout.LayoutParams digitParams = new LinearLayout.LayoutParams(
                    0, Ui.dp(this, 56), 1f);
            if (index < codeLength - 1) {
                digitParams.setMarginEnd(Ui.dp(this, 8));
            }
            cells.addView(cell, digitParams);
            digits[index] = digit;
            cellFrames[index] = cell;
            carets[index] = caret;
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

        View[] activeCaret = new View[1];
        android.animation.ValueAnimator caretBlink = android.animation.ValueAnimator.ofFloat(1f, 0f);
        caretBlink.setDuration(500L);
        caretBlink.setRepeatMode(android.animation.ValueAnimator.REVERSE);
        caretBlink.setRepeatCount(android.animation.ValueAnimator.INFINITE);
        caretBlink.addUpdateListener(animation -> {
            View caret = activeCaret[0];
            if (caret != null && caret.getVisibility() == View.VISIBLE) {
                caret.setAlpha((float) animation.getAnimatedValue());
            }
        });

        Runnable updateCells = () -> {
            String value = code.getText().toString();
            int activeIndex = Math.min(value.length(), codeLength - 1);
            for (int index = 0; index < codeLength; index++) {
                digits[index].setText(index < value.length() ? value.substring(index, index + 1) : "");
                boolean isActiveCell = code.hasFocus() && index == activeIndex;
                digits[index].setSelected(isActiveCell);
                carets[index].setVisibility(isActiveCell ? View.VISIBLE : View.GONE);
                carets[index].setAlpha(1f);
                if (isActiveCell) {
                    positionEmailOtpCaret(cellFrames[index], digits[index], carets[index]);
                    activeCaret[0] = carets[index];
                }
            }
            if (code.hasFocus()) {
                if (!caretBlink.isStarted()) caretBlink.start();
            } else {
                activeCaret[0] = null;
                if (caretBlink.isStarted()) caretBlink.cancel();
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
        field.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(View view) {
            }

            @Override
            public void onViewDetachedFromWindow(View view) {
                activeCaret[0] = null;
                caretBlink.cancel();
            }
        });
        updateCells.run();
        return code;
    }

    private void positionEmailOtpCaret(FrameLayout cell, TextView digit, View caret) {
        if (cell.getWidth() <= 0) {
            cell.post(() -> {
                if (caret.getVisibility() == View.VISIBLE) {
                    positionEmailOtpCaret(cell, digit, caret);
                }
            });
            return;
        }

        int caretWidth = Ui.dp(this, 2);
        String value = digit.getText().toString();
        float textWidth = digit.getPaint().measureText(value);
        int left = value.isEmpty()
                ? (cell.getWidth() - caretWidth) / 2
                : Math.round((cell.getWidth() + textWidth) / 2f + Ui.dp(this, 2));
        int maximumLeft = Math.max(0, cell.getWidth() - caretWidth - Ui.dp(this, 4));
        FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) caret.getLayoutParams();
        params.leftMargin = Math.max(0, Math.min(left, maximumLeft));
        caret.setLayoutParams(params);
    }

    private void showResetForm(LinearLayout content) {
        EditText email = Ui.authInput(this, "Nhập email của tài khoản",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS);
        email.setId(View.generateViewId());
        if (passwordResetEmail != null) {
            email.setText(passwordResetEmail);
        }
        TextView emailLabel = Ui.fieldLabel(this, "Email tài khoản");
        emailLabel.setLabelFor(email.getId());
        Button request = Ui.authPrimaryButton(this, "Gửi mã khôi phục");
        request.setMinHeight(Ui.dp(this, 56));
        Button back = Ui.authLinkButton(this, "Quay lại đăng nhập");
        content.addView(emailLabel, Ui.marginTop(this, Ui.matchWidthWrap(), 48));
        content.addView(email, Ui.marginTop(this, Ui.matchWidthWrap(), 8));
        content.addView(request, Ui.marginTop(this, Ui.matchWidthWrap(), 16));
        content.addView(back, Ui.marginTop(this, Ui.wrap(), 16));
        request.setOnClickListener(view -> {
            String emailValue = email.getText().toString().trim();
            if (emailValue.isEmpty()) {
                showToast("Nhập email trước khi khôi phục mật khẩu.");
                return;
            }
            if (!android.util.Patterns.EMAIL_ADDRESS.matcher(emailValue).matches()) {
                showToast("Nhập địa chỉ email hợp lệ.");
                return;
            }
            passwordResetEmail = emailValue;
            passwordResetCode = null;
            int requestGeneration = ++passwordResetRequestGeneration;
            email.setEnabled(false);
            setLoading(request, true, "Đang kiểm tra email…");
            api.checkPasswordResetEmail(emailValue, new ApiClient.Callback<>() {
                @Override
                public void onSuccess(Boolean exists) {
                    if (requestGeneration != passwordResetRequestGeneration
                            || authScreen != AuthScreen.RESET
                            || !emailValue.equals(passwordResetEmail)) return;
                    if (!Boolean.TRUE.equals(exists)) {
                        email.setEnabled(true);
                        setLoading(request, false, "Gửi mã khôi phục");
                        showToast("Email không tồn tại.");
                        return;
                    }

                    setLoading(request, true, "Đang xếp hàng gửi mã…");
                    api.requestPasswordReset(emailValue, new ApiClient.Callback<>() {
                        @Override
                        public void onSuccess(Void ignored) {
                            email.setEnabled(true);
                            setLoading(request, false, "Gửi mã khôi phục");
                            if (requestGeneration != passwordResetRequestGeneration
                                    || authScreen != AuthScreen.RESET
                                    || !emailValue.equals(passwordResetEmail)) return;
                            showAuth(AuthScreen.RESET_OTP, ScreenDirection.FORWARD);
                            showToast("Đã gửi mã OTP.");
                        }

                        @Override
                        public void onFailure(ApiClient.ApiFailure failure) {
                            email.setEnabled(true);
                            setLoading(request, false, "Gửi mã khôi phục");
                            if (requestGeneration != passwordResetRequestGeneration
                                    || authScreen != AuthScreen.RESET
                                    || !emailValue.equals(passwordResetEmail)) return;
                            showPasswordResetRequestFailure(failure);
                        }
                    });
                }

                @Override
                public void onFailure(ApiClient.ApiFailure failure) {
                    email.setEnabled(true);
                    setLoading(request, false, "Gửi mã khôi phục");
                    if (requestGeneration != passwordResetRequestGeneration
                            || authScreen != AuthScreen.RESET
                            || !emailValue.equals(passwordResetEmail)) return;
                    showFailureToast(failure);
                }
            });
        });
        back.setOnClickListener(view -> showAuth(AuthScreen.LOGIN));
    }

    private void showPasswordResetRequestFailure(ApiClient.ApiFailure failure) {
        if ("PASSWORD_RESET_EMAIL_NOT_FOUND".equals(failure.code())) {
            showToast("Email không tồn tại.");
        } else if ("PASSWORD_RESET_ACCOUNT_UNAVAILABLE".equals(failure.code())) {
            showToast("Tài khoản này chưa thể đặt lại mật khẩu.");
        } else if ("PASSWORD_RESET_RATE_LIMITED".equals(failure.code())) {
            showToast("Bạn đã yêu cầu quá nhiều mã. Hãy thử lại sau.");
        } else {
            showFailureToast(failure);
        }
    }

    private void showPasswordResetOtpForm(LinearLayout content) {
        String email = passwordResetEmail;
        TextView instructions = Ui.body(this,
                "Nhập mã OTP vừa được gửi đến email " + (email == null ? "" : email) + ".");
        instructions.setGravity(Gravity.CENTER_HORIZONTAL);

        FrameLayout codeField = new FrameLayout(this);
        EditText code = createEmailOtpCodeInput(codeField);
        code.setContentDescription("Mã OTP gồm 6 chữ số");
        if (passwordResetCode != null) {
            code.setText(passwordResetCode);
        }

        Button confirm = Ui.authPrimaryButton(this, "Xác nhận");
        confirm.setMinHeight(Ui.dp(this, 56));
        Button resend = Ui.authLinkButton(this, "Gửi lại mã");
        resend.setMinHeight(Ui.dp(this, 48));

        LinearLayout resendRow = Ui.row(this, 0);
        resendRow.setGravity(Gravity.CENTER);
        TextView resendPrompt = Ui.body(this, "Không nhận được mã? ");
        resendPrompt.setTextSize(16);
        resendRow.addView(resendPrompt, Ui.wrap());
        resendRow.addView(resend, Ui.wrap());
        TextView resendCooldown = Ui.body(this, "");
        resendCooldown.setGravity(Gravity.CENTER);
        resendCooldown.setTextSize(16);
        resendCooldown.setMinHeight(Ui.dp(this, 48));
        resendCooldown.setVisibility(View.GONE);

        content.addView(instructions, Ui.marginTop(this, Ui.matchWidthWrap(), 24));
        content.addView(codeField, Ui.marginTop(this, Ui.matchWidthWrap(), 24));
        content.addView(confirm, Ui.marginTop(this, Ui.matchWidthWrap(), 24));
        content.addView(resendRow, Ui.marginTop(this, Ui.matchWidthWrap(), 12));
        content.addView(resendCooldown, Ui.marginTop(this, Ui.matchWidthWrap(), 12));
        renderPasswordResetResendState(email, resendRow, resendCooldown, resend);

        code.setOnEditorActionListener((view, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                confirm.performClick();
                return true;
            }
            return false;
        });
        confirm.setOnClickListener(view -> {
            String value = code.getText().toString();
            if (!value.matches("[0-9]{6}")) {
                showToast("Nhập mã OTP gồm 6 chữ số.");
                return;
            }
            if (passwordResetEmail == null || passwordResetEmail.isBlank()) {
                showToast("Phiên khôi phục đã hết hạn. Hãy nhập lại email.");
                showAuth(AuthScreen.RESET, ScreenDirection.BACK);
                return;
            }
            String verificationEmail = passwordResetEmail;
            code.setEnabled(false);
            setLoading(confirm, true, "Đang xác thực…");
            api.verifyPasswordResetCode(verificationEmail, value, new ApiClient.Callback<>() {
                @Override
                public void onSuccess(Void ignored) {
                    code.setEnabled(true);
                    setLoading(confirm, false, "Xác nhận");
                    if (authScreen != AuthScreen.RESET_OTP
                            || !verificationEmail.equals(passwordResetEmail)) return;
                    passwordResetCode = value;
                    showAuth(AuthScreen.RESET_PASSWORD, ScreenDirection.FORWARD);
                }

                @Override
                public void onFailure(ApiClient.ApiFailure failure) {
                    code.setEnabled(true);
                    setLoading(confirm, false, "Xác nhận");
                    if (authScreen != AuthScreen.RESET_OTP
                            || !verificationEmail.equals(passwordResetEmail)) return;
                    if ("RESET_CODE_INVALID".equals(failure.code())) {
                        showToast("Mã OTP không đúng, đã hết hạn hoặc đã được thay thế. Hãy dùng mã mới nhất.");
                    } else {
                        showFailureToast(failure);
                    }
                }
            });
        });
        resend.setOnClickListener(view -> {
            if (email == null || email.isBlank()) {
                showToast("Phiên khôi phục đã hết hạn. Hãy nhập lại email.");
                showAuth(AuthScreen.RESET, ScreenDirection.BACK);
                return;
            }
            setLoading(resend, true, "Đang gửi lại…");
            api.requestPasswordReset(email, new ApiClient.Callback<>() {
                @Override
                public void onSuccess(Void ignored) {
                    passwordResetResendEmail = email;
                    passwordResetResendDeadlineEpochMillis = System.currentTimeMillis()
                            + PASSWORD_RESET_RESEND_COOLDOWN_MS;
                    if (authScreen != AuthScreen.RESET_OTP || !email.equals(passwordResetEmail)) return;
                    setLoading(resend, false, "Gửi lại mã");
                    passwordResetCode = null;
                    code.setText("");
                    renderPasswordResetResendState(email, resendRow, resendCooldown, resend);
                    showToast("Đã gửi mã OTP.");
                }

                @Override
                public void onFailure(ApiClient.ApiFailure failure) {
                    if (authScreen != AuthScreen.RESET_OTP || !email.equals(passwordResetEmail)) return;
                    setLoading(resend, false, "Gửi lại mã");
                    if ("PASSWORD_RESET_EMAIL_NOT_FOUND".equals(failure.code())) {
                        passwordResetCode = null;
                        showAuth(AuthScreen.RESET, ScreenDirection.BACK);
                    }
                    showPasswordResetRequestFailure(failure);
                }
            });
        });
    }

    private void renderPasswordResetResendState(
            String email, LinearLayout resendRow, TextView cooldownText, Button resend) {
        cancelPasswordResetResendCountdown();
        if (email == null || !email.equals(passwordResetResendEmail)) {
            resendRow.setVisibility(View.VISIBLE);
            cooldownText.setVisibility(View.GONE);
            resend.setEnabled(true);
            resend.setText("Gửi lại mã");
            return;
        }

        long remainingMillis = passwordResetResendDeadlineEpochMillis - System.currentTimeMillis();
        if (remainingMillis <= 0L) {
            passwordResetResendEmail = null;
            passwordResetResendDeadlineEpochMillis = 0L;
            resendRow.setVisibility(View.VISIBLE);
            cooldownText.setVisibility(View.GONE);
            resend.setEnabled(true);
            resend.setText("Gửi lại mã");
            return;
        }

        resendRow.setVisibility(View.GONE);
        cooldownText.setVisibility(View.VISIBLE);
        setPasswordResetCountdownText(cooldownText, remainingMillis);

        Runnable countdown = new Runnable() {
            @Override
            public void run() {
                if (passwordResetResendCountdown != this) return;
                if (authScreen != AuthScreen.RESET_OTP || !email.equals(passwordResetEmail)) {
                    passwordResetResendCountdown = null;
                    return;
                }

                long remaining = passwordResetResendDeadlineEpochMillis - System.currentTimeMillis();
                if (remaining <= 0L) {
                    passwordResetResendEmail = null;
                    passwordResetResendDeadlineEpochMillis = 0L;
                    passwordResetResendCountdown = null;
                    cooldownText.setVisibility(View.GONE);
                    resendRow.setVisibility(View.VISIBLE);
                    resend.setEnabled(true);
                    resend.setText("Gửi lại mã");
                    return;
                }

                setPasswordResetCountdownText(cooldownText, remaining);
                mainHandler.postDelayed(this, passwordResetResendCountdownDelay(remaining));
            }
        };
        passwordResetResendCountdown = countdown;
        mainHandler.postDelayed(countdown, passwordResetResendCountdownDelay(remainingMillis));
    }

    private void setPasswordResetCountdownText(TextView cooldownText, long remainingMillis) {
        String prefix = "Thử lại sau ";
        String seconds = Integer.toString(secondsRemaining(remainingMillis));
        SpannableString text = new SpannableString(prefix + seconds + " giây");
        text.setSpan(new ForegroundColorSpan(getColor(R.color.primary)), prefix.length(),
                prefix.length() + seconds.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        cooldownText.setText(text);
    }

    private int secondsRemaining(long remainingMillis) {
        if (remainingMillis <= 500L) return 0;
        return (int) ((remainingMillis + 999L) / 1_000L);
    }

    private long passwordResetResendCountdownDelay(long remainingMillis) {
        long intervalMillis = remainingMillis <= 1_000L ? 500L : 1_000L;
        return Math.min(intervalMillis, remainingMillis);
    }

    private void cancelPasswordResetResendCountdown() {
        if (passwordResetResendCountdown != null) {
            mainHandler.removeCallbacks(passwordResetResendCountdown);
            passwordResetResendCountdown = null;
        }
    }

    private void showPasswordResetPasswordForm(LinearLayout content) {
        boolean changingPassword = authScreen == AuthScreen.CHANGE_PASSWORD_NEW;
        AuthPasswordField newPasswordField = createAuthPasswordField("Nhập mật khẩu mới");
        EditText newPassword = newPasswordField.input;
        newPassword.setFilters(new InputFilter[]{new InputFilter.LengthFilter(128)});
        AuthPasswordField confirmationField = createAuthPasswordField("Nhập lại mật khẩu mới");
        EditText confirmation = confirmationField.input;
        confirmation.setFilters(new InputFilter[]{new InputFilter.LengthFilter(128)});

        TextView newPasswordLabel = Ui.fieldLabel(this, "Mật khẩu mới");
        newPasswordLabel.setLabelFor(newPassword.getId());
        TextView confirmationLabel = Ui.fieldLabel(this, "Nhập lại mật khẩu mới");
        confirmationLabel.setLabelFor(confirmation.getId());
        Button confirm = Ui.authPrimaryButton(this, "Xác nhận");
        confirm.setMinHeight(Ui.dp(this, 56));

        newPassword.setImeOptions(EditorInfo.IME_ACTION_NEXT);
        newPassword.setNextFocusForwardId(confirmation.getId());
        confirmation.setImeOptions(EditorInfo.IME_ACTION_DONE);
        newPassword.setAutofillHints("newPassword");
        confirmation.setAutofillHints("newPassword");

        content.addView(newPasswordLabel, Ui.marginTop(this, Ui.matchWidthWrap(), 48));
        content.addView(newPasswordField.container, Ui.marginTop(this, Ui.matchWidthWrap(), 8));
        content.addView(confirmationLabel, Ui.marginTop(this, Ui.matchWidthWrap(), 8));
        content.addView(confirmationField.container, Ui.marginTop(this, Ui.matchWidthWrap(), 8));
        content.addView(confirm, Ui.marginTop(this, Ui.matchWidthWrap(), 16));

        confirmation.setOnEditorActionListener((view, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                confirm.performClick();
                return true;
            }
            return false;
        });
        confirm.setOnClickListener(view -> {
            String passwordValue = newPassword.getText().toString();
            String confirmationValue = confirmation.getText().toString();
            if (passwordValue.isEmpty() || confirmationValue.isEmpty()) {
                showToast("Nhập mật khẩu mới vào cả hai ô.");
                return;
            }
            if (passwordValue.length() < 12 || passwordValue.length() > 128) {
                showToast("Mật khẩu cần từ 12 đến 128 ký tự.");
                return;
            }
            if (!passwordValue.equals(confirmationValue)) {
                showToast("Hai mật khẩu chưa giống nhau.");
                return;
            }
            if (changingPassword) {
                submitVerifiedPasswordChange(confirm, passwordValue);
                return;
            }
            if (passwordResetEmail == null || passwordResetCode == null) {
                showToast("Mã OTP đã hết hạn. Hãy xác thực lại.");
                showAuth(AuthScreen.RESET_OTP, ScreenDirection.BACK);
                return;
            }

            String resetEmail = passwordResetEmail;
            String resetCode = passwordResetCode;
            setLoading(confirm, true, "Đang đặt lại mật khẩu…");
            api.confirmPasswordReset(resetEmail, resetCode, passwordValue,
                    new ApiClient.Callback<>() {
                        @Override
                        public void onSuccess(Void ignored) {
                            setLoading(confirm, false, "Xác nhận");
                            if (authScreen == AuthScreen.RESET_PASSWORD
                                    && resetEmail.equals(passwordResetEmail)
                                    && resetCode.equals(passwordResetCode)) {
                                showAuth(AuthScreen.LOGIN, ScreenDirection.BACK);
                            }
                            showToast("Đặt lại mật khẩu thành công, hãy tiếp tục đăng nhập");
                        }

                        @Override
                        public void onFailure(ApiClient.ApiFailure failure) {
                            if (authScreen != AuthScreen.RESET_PASSWORD
                                    || !resetEmail.equals(passwordResetEmail)
                                    || !resetCode.equals(passwordResetCode)) return;
                            setLoading(confirm, false, "Xác nhận");
                            if ("RESET_CODE_INVALID".equals(failure.code())) {
                                passwordResetCode = null;
                                showAuth(AuthScreen.RESET_OTP, ScreenDirection.BACK);
                                showToast("Mã OTP đã hết hạn hoặc được thay thế. Hãy kiểm tra mã mới nhất.");
                            } else {
                                showFailureToast(failure);
                            }
                        }
                    });
        });
    }

    private void clearPasswordResetState() {
        passwordResetEmail = null;
        passwordResetCode = null;
    }

    private void finishSignIn(Session newSession, Button submitButton) {
        String failureStage = "device_id_check";
        try {
            if (!newSession.deviceId().equals(identity.deviceId())) {
                throw new IllegalStateException("Backend trả về một thiết bị không khớp với Android Keystore hiện tại.");
            }
            failureStage = "session_store";
            identities.activate(identity.deviceId());
            api.saveSession(newSession);
            session = newSession;
            loginDeviceApprovalNoticeText = null;
            registerAccountEcdhKey(newSession, submitButton);
        } catch (Exception exception) {
            Log.e(AUTH_DIAGNOSTIC_TAG, "LOGIN_FINALIZATION_FAILED stage=" + failureStage
                    + " exceptionType=" + exception.getClass().getName());
            setLoading(submitButton, false, "Đăng nhập");
            showToast("Không thể lưu phiên đăng nhập. Hãy thử lại.");
        }
    }

    private void registerAccountEcdhKey(Session signedIn, Button submitButton) {
        ensureAccountEcdhKeyRegistered(signedIn, failure -> {
            if (session == null || !session.userId().equals(signedIn.userId())) return;
            if (failure != null) {
                Log.w(AUTH_DIAGNOSTIC_TAG, "ACCOUNT_ECDH_KEY_REGISTRATION_FAILED"
                        + " failureType=" + failure.getClass().getName());
                api.logout(new ApiClient.Callback<>() {
                    @Override public void onSuccess(Void ignored) { finishAccountKeyRegistrationFailure(submitButton); }
                    @Override public void onFailure(ApiClient.ApiFailure ignored) {
                        finishAccountKeyRegistrationFailure(submitButton);
                    }
                });
                return;
            }
            showToast("Đăng nhập thành công.");
            showHome(Tab.CHATS);
            ensureNotificationPermissionAndRegisterToken();
            openPendingNotificationConversation();
            connectRealtime();
            syncCurrentAccount();
        });
    }

    private void ensureAccountEcdhKeyRegistered(Session signedIn, AccountKeyRegistrationCallback callback) {
        cryptoIo.execute(() -> {
            try {
                AccountIdentityManager.AccountIdentity existing = accountIdentities.load(signedIn.userId());
                if (existing != null) {
                    submitAccountEcdhKey(signedIn, existing, callback);
                    return;
                }
                mainHandler.post(() -> api.accountEcdhKeyStatus(signedIn.userId().toString(), new ApiClient.Callback<>() {
                    @Override public void onSuccess(Boolean registered) {
                        if (registered) {
                            callback.onComplete(new ApiClient.ApiFailure(0, "ACCOUNT_ECDH_PRIVATE_KEY_MISSING",
                                    "Cần chuyển khóa tài khoản từ thiết bị đang giữ khóa."));
                            return;
                        }
                        cryptoIo.execute(() -> {
                            try {
                                if (session == null || !session.userId().equals(signedIn.userId())) return;
                                submitAccountEcdhKey(signedIn, accountIdentities.loadOrCreate(signedIn.userId()), callback);
                            } catch (Exception failure) {
                                mainHandler.post(() -> callback.onComplete(failure));
                            }
                        });
                    }
                    @Override public void onFailure(ApiClient.ApiFailure failure) { callback.onComplete(failure); }
                }));
            } catch (Exception failure) {
                mainHandler.post(() -> callback.onComplete(failure));
            }
        });
    }

    private void submitAccountEcdhKey(Session signedIn, AccountIdentityManager.AccountIdentity accountIdentity,
            AccountKeyRegistrationCallback callback) {
        byte[] publicKey = null;
        byte[] payload = null;
        byte[] signature = null;
        try {
            publicKey = accountIdentity.publicKey();
            payload = DeviceSwitchKeyTransfer.accountKeyPayload(signedIn.userId(), 1, publicKey);
            signature = identities.sign(identity.deviceId(), payload);
            String encodedPublicKey = com.chatapp.android.crypto.Base64Url.encode(publicKey);
            String encodedSignature = com.chatapp.android.crypto.Base64Url.encode(signature);
            mainHandler.post(() -> api.registerAccountEcdhKey(signedIn.userId().toString(), 1, encodedPublicKey, encodedSignature,
                    new ApiClient.Callback<>() {
                        @Override public void onSuccess(Void ignored) { callback.onComplete(null); }
                        @Override public void onFailure(ApiClient.ApiFailure failure) { callback.onComplete(failure); }
                    }));
        } catch (Exception exception) {
            mainHandler.post(() -> callback.onComplete(exception));
        } finally {
            if (publicKey != null) java.util.Arrays.fill(publicKey, (byte) 0);
            if (payload != null) java.util.Arrays.fill(payload, (byte) 0);
            if (signature != null) java.util.Arrays.fill(signature, (byte) 0);
        }
    }

    private void finishAccountKeyRegistrationFailure(Button submitButton) {
        api.clearSession();
        session = null;
        setLoading(submitButton, false, "Đăng nhập");
        showAuth(AuthScreen.LOGIN, ScreenDirection.BACK);
        showToast("Không thể mở khóa tài khoản. Hãy chuyển khóa từ thiết bị hiện tại.");
    }

    private void beginDeviceSwitch(String token) {
        if (token == null || token.isBlank()) {
            showToast("Không thể tiếp tục yêu cầu chuyển đổi. Hãy đăng nhập lại.");
            showAuth(AuthScreen.LOGIN, ScreenDirection.BACK);
            return;
        }
        loginTotpChallengeToken = null;
        deviceSwitchToken = token;
        deviceSwitchAccountId = null;
        deviceSwitchManifest = null;
        deviceSwitchStatus = null;
        deviceSwitchAccountKeyConfirmed = false;
        scannedDeviceSwitchQr = null;
        deviceSwitchQrFetchInFlight = false;
        deviceSwitchStatusInFlight = false;
        deviceSwitchWorkStarted = false;
        deviceSwitchRetryRequired = false;
        deviceSwitchHistoryRetries = 0;
        api.setDeviceSwitchToken(token);
        showAuth(AuthScreen.DEVICE_SWITCH_WAITING);
        showToast("Thiết bị mới đang chờ xác nhận chuyển đổi.");
        if (activityResumed) {
            mainHandler.removeCallbacks(deviceSwitchPoll);
            mainHandler.post(deviceSwitchPoll);
        }
    }

    private void checkDeviceSwitchStatus() {
        if (deviceSwitchToken == null || deviceSwitchStatusInFlight || !networkAvailable) {
            mainHandler.postDelayed(deviceSwitchPoll, 3500);
            return;
        }
        deviceSwitchStatusInFlight = true;
        api.deviceSwitchStatus(new ApiClient.Callback<>() {
            @Override public void onSuccess(Models.DeviceSwitchStatus status) {
                deviceSwitchStatusInFlight = false;
                if (deviceSwitchToken == null || status == null) return;
                deviceSwitchAccountId = status.userId.toString();
                deviceSwitchStatus = status;
                deviceSwitchAccountKeyConfirmed = status.accountKeyConfirmed;
                switch (status.status) {
                    case "WAITING_SOURCE_APPROVAL" -> {
                        setDeviceSwitchScanEnabled(deviceSwitchRetryRequired
                                || (!status.accountKeyConfirmed && scannedDeviceSwitchQr == null));
                        mainHandler.postDelayed(deviceSwitchPoll, 3000);
                    }
                    case "TRANSFERRING_KEYS" -> {
                        setDeviceSwitchScanEnabled(deviceSwitchRetryRequired
                                || (!status.accountKeyConfirmed && scannedDeviceSwitchQr == null));
                        mainHandler.postDelayed(deviceSwitchPoll, 3000);
                    }
                    case "KEYS_READY" -> {
                        setDeviceSwitchScanEnabled(deviceSwitchRetryRequired
                                || (!status.accountKeyConfirmed && scannedDeviceSwitchQr == null));
                        if (!status.accountKeyConfirmed || deviceSwitchRetryRequired) {
                            mainHandler.postDelayed(deviceSwitchPoll, 3000);
                        } else {
                            mainHandler.removeCallbacks(deviceSwitchPoll);
                            if (!deviceSwitchWorkStarted) startDeviceSwitchTransfer();
                        }
                    }
                    case "REJECTED" -> {
                        clearDeviceSwitchAttempt(true);
                        showAuth(AuthScreen.LOGIN, ScreenDirection.BACK);
                        showToast("Thiết bị hiện tại đã hủy yêu cầu chuyển đổi.");
                    }
                    default -> {
                        clearDeviceSwitchAttempt(true);
                        showAuth(AuthScreen.LOGIN, ScreenDirection.BACK);
                        showToast("Yêu cầu chuyển đổi không còn hoạt động. Hãy đăng nhập lại.");
                    }
                }
            }

            @Override public void onFailure(ApiClient.ApiFailure failure) {
                deviceSwitchStatusInFlight = false;
                setDeviceSwitchScanEnabled(deviceSwitchRetryRequired || (deviceSwitchStatus != null
                        && !deviceSwitchAccountKeyConfirmed && scannedDeviceSwitchQr == null));
                if (deviceSwitchToken != null && failure.requiresSignIn()) {
                    clearDeviceSwitchAttempt(true);
                    showAuth(AuthScreen.LOGIN, ScreenDirection.BACK);
                    showToast("Yêu cầu chuyển đổi đã hết hạn. Hãy đăng nhập lại.");
                    return;
                }
                mainHandler.postDelayed(deviceSwitchPoll, 5000);
            }
        });
    }

    private void startDeviceSwitchTransfer() {
        if (deviceSwitchToken == null || deviceSwitchAccountId == null || deviceSwitchWorkStarted
                || !deviceSwitchAccountKeyConfirmed) return;
        deviceSwitchWorkStarted = true;
        deviceSwitchRetryRequired = false;
        deviceSwitchHistoryRetries = 0;
        showAuth(AuthScreen.DEVICE_SWITCH_PROGRESS);
        api.deviceSwitchManifest(new ApiClient.Callback<>() {
            @Override public void onSuccess(Models.DeviceSwitchManifest manifest) {
                if (deviceSwitchToken == null) return;
                deviceSwitchManifest = manifest;
                api.groupKeysForDeviceSync(new ApiClient.Callback<>() {
                    @Override public void onSuccess(List<Models.GroupKeyForSync> keys) {
                        if (keys == null || keys.size() != manifest.totalConversationKeys) {
                            failDeviceSwitch("Chưa nhận đủ khóa cuộc trò chuyện. Hãy thử lại.");
                            return;
                        }
                        restoreDeviceSwitchGroupKey(keys, 0);
                    }

                    @Override public void onFailure(ApiClient.ApiFailure failure) {
                        failDeviceSwitch(failure, "Không thể tải danh sách khóa.");
                    }
                });
            }

            @Override public void onFailure(ApiClient.ApiFailure failure) {
                failDeviceSwitch(failure, "Không thể kiểm tra dữ liệu cần chuyển.");
            }
        });
    }

    private void restoreDeviceSwitchGroupKey(List<Models.GroupKeyForSync> keys, int index) {
        if (deviceSwitchToken == null || deviceSwitchManifest == null) return;
        if (index >= keys.size()) {
            downloadDeviceSwitchPreviews();
            return;
        }
        Models.GroupKeyForSync key = keys.get(index);
        conversationKeys.restoreGroupKey(key.conversationId, key.keyId, identity, new ApiClient.Callback<>() {
            @Override public void onSuccess(Void ignored) { restoreDeviceSwitchGroupKey(keys, index + 1); }
            @Override public void onFailure(ApiClient.ApiFailure failure) {
                failDeviceSwitch(failure, "Không thể lưu khóa nhóm vào thiết bị mới.");
            }
        });
    }

    private void downloadDeviceSwitchPreviews() {
        if (deviceSwitchToken == null || deviceSwitchManifest == null || deviceSwitchAccountId == null) return;
        chatRepository.restoreDeviceSwitchPreviews(deviceSwitchAccountId, deviceSwitchManifest,
                null, new ChatRepository.Callback<>() {
                    @Override public void onSuccess(List<Models.DownloadedConversationHistory> histories) {
                        api.completeDeviceSwitch(histories, new ApiClient.Callback<>() {
                            @Override public void onSuccess(Session newSession) {
                                finishDeviceSwitch(newSession);
                            }

                            @Override public void onFailure(ApiClient.ApiFailure failure) {
                                if (("DEVICE_SWITCH_HISTORY_CHANGED".equals(failure.code())
                                        || "DEVICE_SWITCH_HISTORY_INCOMPLETE".equals(failure.code()))
                                        && deviceSwitchHistoryRetries++ < 3) {
                                    refreshDeviceSwitchManifestAndHistory();
                                } else {
                                    failDeviceSwitch(failure, "Chưa thể hoàn tất chuyển đổi thiết bị.");
                                }
                            }
                        });
                    }

                    @Override public void onFailure(Exception failure) {
                        if (failure instanceof ApiClient.ApiFailure apiFailure) {
                            failDeviceSwitch(apiFailure, "Không thể tải tin nhắn gần nhất.");
                        } else {
                            failDeviceSwitch("Không thể lưu tin nhắn gần nhất vào thiết bị mới.");
                        }
                    }
                });
    }

    private void refreshDeviceSwitchManifestAndHistory() {
        api.deviceSwitchManifest(new ApiClient.Callback<>() {
            @Override public void onSuccess(Models.DeviceSwitchManifest manifest) {
                deviceSwitchManifest = manifest;
                downloadDeviceSwitchPreviews();
            }

            @Override public void onFailure(ApiClient.ApiFailure failure) {
                failDeviceSwitch(failure, "Không thể cập nhật danh sách lịch sử.");
            }
        });
    }

    private void finishDeviceSwitch(Session newSession) {
        try {
            if (newSession == null || !newSession.deviceId().equals(identity.deviceId())
                    || (deviceSwitchAccountId != null && !newSession.userId().toString().equals(deviceSwitchAccountId))) {
                throw new IllegalStateException("The switched session does not match the target device.");
            }
            identities.activate(identity.deviceId());
            api.clearDeviceSwitchToken();
            deviceSwitchToken = null;
            deviceSwitchStatusInFlight = false;
            deviceSwitchManifest = null;
            deviceSwitchStatus = null;
            deviceSwitchAccountKeyConfirmed = false;
            scannedDeviceSwitchQr = null;
            deviceSwitchQrFetchInFlight = false;
            mainHandler.removeCallbacks(deviceSwitchQrEnvelopePoll);
            deviceSwitchWorkStarted = false;
            mainHandler.removeCallbacks(deviceSwitchPoll);
            api.saveSession(newSession);
            session = newSession;
            enterDeviceSwitchHome();
            showToast("Chuyển đổi thiết bị thành công.");
        } catch (Exception exception) {
            failDeviceSwitch("Không thể hoàn tất phiên đăng nhập trên thiết bị mới.");
        }
    }

    private void enterDeviceSwitchHome() {
        if (session == null) return;
        showHome(Tab.CHATS);
        ensureNotificationPermissionAndRegisterToken();
        openPendingNotificationConversation();
        connectRealtime();
        syncCurrentAccount();
    }

    private void cancelDeviceSwitch() {
        if (deviceSwitchToken == null) {
            showAuth(AuthScreen.LOGIN, ScreenDirection.BACK);
            return;
        }
        api.cancelDeviceSwitch(new ApiClient.Callback<>() {
            @Override public void onSuccess(Void ignored) {
                clearDeviceSwitchAttempt(true);
                showAuth(AuthScreen.LOGIN, ScreenDirection.BACK);
                showToast("Đã hủy yêu cầu chuyển đổi.");
            }

            @Override public void onFailure(ApiClient.ApiFailure failure) {
                showFailureToast(failure, "Không thể hủy yêu cầu lúc này.");
                handleAuthFailure(failure);
            }
        });
    }

    private void clearDeviceSwitchAttempt(boolean clearLocalTransferData) {
        String accountId = deviceSwitchAccountId;
        mainHandler.removeCallbacks(deviceSwitchPoll);
        mainHandler.removeCallbacks(deviceSwitchQrEnvelopePoll);
        scannedDeviceSwitchQr = null;
        deviceSwitchQrFetchInFlight = false;
        deviceSwitchToken = null;
        deviceSwitchStatusInFlight = false;
        deviceSwitchWorkStarted = false;
        deviceSwitchManifest = null;
        deviceSwitchStatus = null;
        deviceSwitchAccountKeyConfirmed = false;
        deviceSwitchScanButton = null;
        deviceSwitchAccountId = null;
        deviceSwitchRetryRequired = false;
        api.clearDeviceSwitchToken();
        if (clearLocalTransferData) {
            conversationKeyStore.clearAll();
            conversationKeys.clearPublicContexts();
            if (accountId != null) {
                try {
                    accountIdentities.clear(UUID.fromString(accountId));
                } catch (Exception ignored) {
                    // The transfer is already being discarded; the next attempt can report local cleanup failure.
                }
                chatRepository.clearAccount(accountId, new ChatRepository.Callback<>() {
                    @Override public void onSuccess(Void ignored) { }
                    @Override public void onFailure(Exception failure) {
                        showToast("Không thể xóa dữ liệu tải dở khỏi thiết bị.");
                    }
                });
            }
        }
    }

    private void failDeviceSwitch(ApiClient.ApiFailure failure, String fallback) {
        deviceSwitchWorkStarted = false;
        if (deviceSwitchToken != null && !failure.requiresSignIn()) showDeviceSwitchRetry();
        showFailureToast(failure, fallback);
        handleAuthFailure(failure);
    }

    private void failDeviceSwitch(String message) {
        deviceSwitchWorkStarted = false;
        if (deviceSwitchToken != null) showDeviceSwitchRetry();
        showToast(message);
    }

    private void showDeviceSwitchRetry() {
        deviceSwitchRetryRequired = true;
        showAuth(AuthScreen.DEVICE_SWITCH_WAITING, ScreenDirection.BACK);
        mainHandler.removeCallbacks(deviceSwitchPoll);
        if (activityResumed) mainHandler.postDelayed(deviceSwitchPoll, 3000);
    }

    private void showDeviceSwitchWaiting(LinearLayout content) {
        ImageView qrScanner = new ImageView(this);
        qrScanner.setImageResource(R.drawable.qr_scanner_transparent);
        qrScanner.setScaleType(ImageView.ScaleType.FIT_CENTER);
        qrScanner.setContentDescription("Biểu tượng quét mã QR");
        LinearLayout.LayoutParams qrScannerParams = new LinearLayout.LayoutParams(
                Ui.dp(this, 256), Ui.dp(this, 256));
        qrScannerParams.topMargin = Ui.dp(this, 16);
        content.addView(qrScanner, qrScannerParams);

        TextView description = Ui.body(this, deviceSwitchRetryRequired
                ? "Nhấn Thử lại để tiếp tục chuyển đổi thiết bị."
                : "Truy cập tính năng chuyển đổi thiết bị đang giữ phiên đăng nhập để quét mã QR");
        description.setGravity(Gravity.CENTER);
        content.addView(description, Ui.marginTop(this, Ui.matchWidthWrap(), 20));
        View spacer = new View(this);
        content.addView(spacer, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        deviceSwitchScanButton = Ui.primaryButton(this, deviceSwitchRetryRequired ? "Thử lại" : "Quét mã QR");
        deviceSwitchScanButton.setMinHeight(Ui.dp(this, 44));
        deviceSwitchScanButton.setEnabled(deviceSwitchRetryRequired);
        deviceSwitchScanButton.setAlpha(deviceSwitchRetryRequired ? 1f : 0.5f);
        content.addView(deviceSwitchScanButton, Ui.matchWidthWrap());
        deviceSwitchScanButton.setOnClickListener(view -> {
            if (deviceSwitchRetryRequired) startDeviceSwitchTransfer();
            else scanDeviceSwitchQr();
        });
    }

    private void setDeviceSwitchScanEnabled(boolean enabled) {
        if (deviceSwitchScanButton == null) return;
        deviceSwitchScanButton.setEnabled(enabled);
        deviceSwitchScanButton.setAlpha(enabled ? 1f : 0.5f);
    }

    private void scanDeviceSwitchQr() {
        if (deviceSwitchToken == null) {
            showToast("Yêu cầu chuyển đổi không còn hoạt động. Hãy đăng nhập lại.");
            return;
        }
        api.deviceSwitchStatus(new ApiClient.Callback<>() {
            @Override public void onSuccess(Models.DeviceSwitchStatus status) {
                if (deviceSwitchToken == null || status == null) return;
                deviceSwitchStatus = status;
                deviceSwitchAccountId = status.userId.toString();
                if ("REJECTED".equals(status.status)) {
                    checkDeviceSwitchStatus();
                    return;
                }
                setDeviceSwitchScanEnabled(true);
                new IntentIntegrator(MainActivity.this)
                        .setDesiredBarcodeFormats(IntentIntegrator.QR_CODE)
                        .setPrompt("Quét mã QR trên thiết bị hiện tại")
                        .setBeepEnabled(false)
                        .setOrientationLocked(true)
                        .initiateScan();
            }

            @Override public void onFailure(ApiClient.ApiFailure failure) {
                showFailureToast(failure, "Không thể kiểm tra yêu cầu chuyển đổi.");
                handleAuthFailure(failure);
            }
        });
    }

    private void handleDeviceSwitchQr(String qrValue) {
        Models.DeviceSwitchStatus expected = deviceSwitchStatus;
        if (qrValue == null || expected == null || identity == null || deviceSwitchToken == null) {
            showToast("Chưa sẵn sàng nhận mã chuyển đổi.");
            return;
        }
        try {
            if (new JSONObject(qrValue).optInt("version") == 2) {
                claimScannedDeviceSwitchQr(qrValue, expected);
                return;
            }
        } catch (Exception ignored) {
            // All invalid or obsolete QR formats use the same message below.
        }
        showToast("Mã QR không hợp lệ hoặc đã hết hạn.");
    }

    private void claimScannedDeviceSwitchQr(String qrValue, Models.DeviceSwitchStatus expected) {
        String switchToken = deviceSwitchToken;
        if (switchToken == null || deviceSwitchQrFetchInFlight) return;
        deviceSwitchQrFetchInFlight = true;
        showAuth(AuthScreen.DEVICE_SWITCH_PROGRESS);
        cryptoIo.execute(() -> {
            try {
                String pairingToken = DeviceSwitchKeyTransfer.validateQrOffer(qrValue, expected);
                mainHandler.post(() -> {
                    if (!switchToken.equals(deviceSwitchToken)) {
                        deviceSwitchQrFetchInFlight = false;
                        return;
                    }
                    api.claimDeviceSwitchQr(pairingToken, new ApiClient.Callback<>() {
                        @Override public void onSuccess(Void ignored) {
                            deviceSwitchQrFetchInFlight = false;
                            if (!switchToken.equals(deviceSwitchToken)) return;
                            scannedDeviceSwitchQr = qrValue;
                            mainHandler.removeCallbacks(deviceSwitchQrEnvelopePoll);
                            mainHandler.post(deviceSwitchQrEnvelopePoll);
                        }

                        @Override public void onFailure(ApiClient.ApiFailure failure) {
                            deviceSwitchQrFetchInFlight = false;
                            if (!switchToken.equals(deviceSwitchToken)) return;
                            showDeviceSwitchScanner();
                            showFailureToast(failure, "Không thể ghép thiết bị. Hãy quét lại.");
                            handleAuthFailure(failure);
                        }
                    });
                });
            } catch (Exception exception) {
                mainHandler.post(() -> {
                    deviceSwitchQrFetchInFlight = false;
                    if (switchToken.equals(deviceSwitchToken)) {
                        showDeviceSwitchScanner();
                        showToast("Mã QR không hợp lệ hoặc đã hết hạn.");
                    }
                });
            }
        });
    }

    private void pollDeviceSwitchQrEnvelope() {
        String qrValue = scannedDeviceSwitchQr;
        String switchToken = deviceSwitchToken;
        Models.DeviceSwitchStatus expected = deviceSwitchStatus;
        DeviceIdentityManager.DeviceIdentity target = identity;
        if (qrValue == null || switchToken == null || expected == null || target == null
                || deviceSwitchAccountKeyConfirmed || deviceSwitchQrFetchInFlight) return;
        if (!networkAvailable) {
            mainHandler.postDelayed(deviceSwitchQrEnvelopePoll, 5000);
            return;
        }
        deviceSwitchQrFetchInFlight = true;
        api.receiveDeviceSwitchQrEnvelope(new ApiClient.Callback<>() {
            @Override public void onSuccess(String envelope) {
                if (!switchToken.equals(deviceSwitchToken) || !qrValue.equals(scannedDeviceSwitchQr)) {
                    deviceSwitchQrFetchInFlight = false;
                    return;
                }
                if (envelope == null || envelope.isBlank()) {
                    deviceSwitchQrFetchInFlight = false;
                    mainHandler.postDelayed(deviceSwitchQrEnvelopePoll, 2500);
                    return;
                }
                cryptoIo.execute(() -> {
                    try {
                        String proof = DeviceSwitchKeyTransfer.importQrOffer(
                                qrValue, envelope, expected, target, identities, accountIdentities);
                        mainHandler.post(() -> {
                            if (!switchToken.equals(deviceSwitchToken)) {
                                deviceSwitchQrFetchInFlight = false;
                                return;
                            }
                            api.confirmDeviceSwitchAccountKey(proof, new ApiClient.Callback<>() {
                                @Override public void onSuccess(Void ignored) {
                                    deviceSwitchQrFetchInFlight = false;
                                    if (!switchToken.equals(deviceSwitchToken)) return;
                                    scannedDeviceSwitchQr = null;
                                    deviceSwitchAccountKeyConfirmed = true;
                                    showToast("Đã nhận khóa tài khoản an toàn.");
                                    checkDeviceSwitchStatus();
                                }

                                @Override public void onFailure(ApiClient.ApiFailure failure) {
                                    deviceSwitchQrFetchInFlight = false;
                                    if (!switchToken.equals(deviceSwitchToken)) return;
                                    showFailureToast(failure, "Không thể xác nhận khóa tài khoản.");
                                    handleAuthFailure(failure);
                                    if (deviceSwitchToken != null) mainHandler.postDelayed(deviceSwitchQrEnvelopePoll, 5000);
                                }
                            });
                        });
                    } catch (Exception exception) {
                        mainHandler.post(() -> {
                            deviceSwitchQrFetchInFlight = false;
                            scannedDeviceSwitchQr = null;
                            if (switchToken.equals(deviceSwitchToken)) {
                                showDeviceSwitchScanner();
                                showToast("Không thể mở khóa từ mã QR. Hãy thử lại.");
                            }
                        });
                    }
                });
            }

            @Override public void onFailure(ApiClient.ApiFailure failure) {
                deviceSwitchQrFetchInFlight = false;
                if (!switchToken.equals(deviceSwitchToken)) return;
                if ("DEVICE_SWITCH_QR_EXPIRED".equals(failure.code())) {
                    scannedDeviceSwitchQr = null;
                    showDeviceSwitchScanner();
                    showToast("Mã QR đã hết hạn. Hãy quét mã mới.");
                } else {
                    handleAuthFailure(failure);
                    if (deviceSwitchToken != null) mainHandler.postDelayed(deviceSwitchQrEnvelopePoll, 5000);
                }
            }
        });
    }

    private void showDeviceSwitchScanner() {
        deviceSwitchRetryRequired = false;
        showAuth(AuthScreen.DEVICE_SWITCH_WAITING, ScreenDirection.BACK);
        setDeviceSwitchScanEnabled(true);
    }

    private void showDeviceSwitchComplete(LinearLayout content) {
        TextView description = Ui.body(this, "Khóa và lịch sử trò chuyện đã sẵn sàng trên thiết bị này.");
        description.setGravity(Gravity.CENTER);
        content.addView(description, Ui.marginTop(this, Ui.matchWidthWrap(), 20));
        Button home = Ui.authPrimaryButton(this, "Quay về màn hình chính");
        content.addView(home, Ui.marginTop(this, Ui.matchWidthWrap(), 28));
        home.setOnClickListener(view -> enterDeviceSwitchHome());
    }

    private void showHome(Tab tab) {
        ScreenDirection direction = (selectedConversation != null && tab == Tab.CHATS)
                || (profileDestination != null && tab == Tab.PROFILE)
                ? ScreenDirection.BACK : ScreenDirection.FORWARD;
        showHome(tab, direction);
    }

    private void showHome(Tab tab, ScreenDirection direction) {
        boolean leavingDeviceSwitchQr = profileDestination == ProfileDestination.DEVICE_SYNC_QR;
        if (isDeviceSwitchSourceDestination(profileDestination) && !sourceQrWaitingInBackground) clearSourceDeviceSwitchQr();
        if (profileDestination != null && isTotpDestination(profileDestination)) cancelPendingTotpSetup();
        if (!passwordChangeSubmitInFlight) clearPasswordChangeChallenge(true);
        removeProfileDestinationObserver();
        removeHomeDataObservers();
        removeConversationMessagesObserver();
        if (hasActiveHomeShell()) {
            switchHomeTab(tab, direction);
            if (leavingDeviceSwitchQr) discardDeviceSwitchQrBitmap();
            return;
        }
        ScreenSwap swap = beginScreenSwap("home:" + tab.name(), direction);
        userSearchRequestGeneration++;
        if (pendingUserSearch != null) {
            mainHandler.removeCallbacks(pendingUserSearch);
            pendingUserSearch = null;
        }
        globalUserSearchQuery = "";
        globalSearchConversationRows.clear();
        globalSearchField = null;
        authScreen = null;
        profileDestination = null;
        profileDestinationHistory.clear();
        selectedConversation = null;
        pendingDirectConversationId = null;
        pendingDirectFriend = null;
        pendingDirectCreationInProgress = false;
        conversationHistoryContextMode = false;
        if (conversationSearchField != null) conversationSearchField.setText("");
        conversationSearchGeneration++;
        conversationSearchActive = false;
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
        conversationSearchResults = null;
        conversationSearchAdapter = null;
        conversationTimelineView = null;
        conversationTimelineAdapter = null;
        conversationComposer = null;
        conversationAttachButton = null;
        conversationImageButton = null;
        conversationSendButton = null;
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
                        getDrawable(R.drawable.bg_global_search_focused).mutate()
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
        shell.addView(divider, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 1)));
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
        if (leavingDeviceSwitchQr) discardDeviceSwitchQrBitmap();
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
                        GLOBAL_SEARCH_DEBOUNCE_MS);
            }

            @Override
            public void afterTextChanged(Editable value) { }
        });
        search.setOnEditorActionListener((view, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                hideSoftKeyboard(search);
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
            filters.addView(directFilter, new RadioGroup.LayoutParams(0, Ui.dp(this, 48), 1));
            filters.addView(groupFilter, new RadioGroup.LayoutParams(0, Ui.dp(this, 48), 1));
            filterTrackView = new FrameLayout(this);
            filterTrackView.addView(filters, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            filterIndicatorView = new View(this);
            filterIndicatorView.setBackgroundColor(getColor(R.color.chat_accent));
            filterIndicatorView.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            filterTrackView.addView(filterIndicatorView, new FrameLayout.LayoutParams(
                    1, Ui.dp(this, 2), Gravity.BOTTOM | Gravity.LEFT));
            LinearLayout filterRow = Ui.row(this, 0);
            filterRow.setBackgroundColor(getColor(R.color.surface));
            filterRow.setPadding(0, 0, 0, 0);
            filterRow.addView(filterTrackView, new LinearLayout.LayoutParams(0, Ui.dp(this, 48), 1));
            normal.addView(filterRow, Ui.matchWidthWrap());
            View filterDivider = new View(this);
            filterDivider.setBackgroundColor(getColor(R.color.chat_divider));
            normal.addView(filterDivider, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 1)));
            styleChatFilters(directFilter, groupFilter, chatFilter);
            filters.check(chatFilter == ChatFilter.DIRECT ? directFilter.getId() : groupFilter.getId());
        }

        ScrollView pageScroll = new ScrollView(this);
        hideScrollbars(pageScroll);
        pageScroll.setFillViewport(tab == Tab.PROFILE || tab == Tab.CHATS);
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
        globalSearchConversationRows.clear();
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
        } else if (search.getText().toString().trim().isEmpty()) {
            results.removeAllViews();
        }
    }

    private void scheduleUserSearch(String query, LinearLayout results, long delayMillis) {
        if (pendingUserSearch != null) mainHandler.removeCallbacks(pendingUserSearch);
        userSearchRequestGeneration++;
        results.removeAllViews();
        String requestedQuery = query.trim();
        pendingUserSearch = () -> renderGlobalUserSearch(requestedQuery, results);
        mainHandler.postDelayed(pendingUserSearch, delayMillis);
    }

    private void renderGlobalUserSearch(String query, LinearLayout results) {
        int requestGeneration = ++userSearchRequestGeneration;
        results.removeAllViews();
        if (query.isEmpty()) {
            globalSearchConversationRows.clear();
            cachedGlobalRemoteSearchQuery = "";
            cachedGlobalRemoteSearchProfiles = List.of();
            cachedGlobalRemoteSearchComplete = false;
            return;
        }
        if (query.length() < 2) {
            cachedGlobalRemoteSearchQuery = query;
            cachedGlobalRemoteSearchProfiles = List.of();
            cachedGlobalRemoteSearchComplete = false;
            return;
        }
        cachedGlobalRemoteSearchQuery = query;
        cachedGlobalRemoteSearchProfiles = List.of();
        cachedGlobalRemoteSearchComplete = false;
        api.searchUsers(query, new ApiClient.Callback<>() {
            @Override
            public void onSuccess(List<Models.Profile> profiles) {
                if (requestGeneration != userSearchRequestGeneration || profileDestination != null || authScreen != null) return;
                cachedGlobalRemoteSearchQuery = query;
                cachedGlobalRemoteSearchProfiles = profiles == null ? List.of() : List.copyOf(profiles);
                cachedGlobalRemoteSearchComplete = true;
                syncGlobalSearchSentFriendRequests(cachedGlobalRemoteSearchProfiles);
                results.removeAllViews();
                renderGlobalRemoteSearchResults(cachedGlobalRemoteSearchProfiles, query, results);
            }

            @Override
            public void onFailure(ApiClient.ApiFailure failure) {
                if (requestGeneration != userSearchRequestGeneration || profileDestination != null || authScreen != null) return;
                results.removeAllViews();
                showFailureToast(failure);
                handleAuthFailure(failure);
            }
        });
    }

    private void syncGlobalSearchSentFriendRequests(List<Models.Profile> profiles) {
        String accountId = currentAccountId();
        if (accountId == null) return;
        for (Models.Profile candidate : profiles) {
            String requestKey = accountId + "_" + candidate.id;
            if (candidate.friendRequestSent) {
                globalSearchSentFriendRequests.add(requestKey);
            } else {
                globalSearchSentFriendRequests.remove(requestKey);
            }
        }
    }

    private void renderGlobalRemoteSearchResults(List<Models.Profile> profiles,
            String query, LinearLayout results) {
        removeTaggedGlobalSearchResult(results, GLOBAL_SEARCH_REMOTE_TAG);
        LinearLayout remoteResults = Ui.column(this, 0);
        remoteResults.setTag(GLOBAL_SEARCH_REMOTE_TAG);
        ArrayList<Models.Profile> remoteProfiles = new ArrayList<>();
        for (Models.Profile candidate : profiles) {
            if (session != null && candidate.id.equals(session.userId())) continue;
            remoteProfiles.add(candidate);
        }
        if (remoteProfiles.isEmpty()) {
            return;
        }
        if (results.getChildCount() > 0) addProfileDivider(remoteResults);
        for (Models.Profile candidate : remoteProfiles) {
            remoteResults.addView(profileSearchRow(candidate, query), Ui.matchWidthWrap());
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
        removeTaggedGlobalSearchResult(homeSearchResults, GLOBAL_SEARCH_REMOTE_TAG);
        if (cachedGlobalRemoteSearchComplete && query.equals(cachedGlobalRemoteSearchQuery)) {
            renderGlobalRemoteSearchResults(cachedGlobalRemoteSearchProfiles, query, homeSearchResults);
        }
    }

    private void observeGlobalSearchCache() {
        String accountId = currentAccountId();
        if (accountId == null || chatRepository == null || globalSearchConversationsSource != null) return;
        globalSearchConversationsSource = chatRepository.observeVisibleConversations(accountId);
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
        globalSearchConversationRows.clear();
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
        TextView result = homeListState("");
        result.setVisibility(View.GONE);
        FrameLayout resultContainer = new FrameLayout(this);
        resultContainer.addView(result, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP));
        content.addView(resultContainer, Ui.matchWidthWrap());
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
        homeConversationsSource = chatRepository.observeVisibleConversations(accountId);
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
                List<Models.Conversation> displayedConversations = loadedConversations[0];
                renderHomeConversations(conversationList, result,
                        displayedConversations == null ? List.of() : displayedConversations, "");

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
                        if (loadedConversations[0] != displayedConversations) {
                            renderHomeConversations(conversationList, result, loadedConversations[0], "");
                        }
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
            result.setVisibility(View.GONE);
            list.removeAllViews();
            return;
        }
        if (conversations.isEmpty() && homeSyncLastFailed) {
            list.removeAllViews();
            showChatListResult(result, "Chưa có đoạn chat nào được lưu trên thiết bị.", true);
            return;
        }
        renderConversationList(list, result, conversations, query);
    }

    private void showChatListResult(TextView result, String message, boolean empty) {
        result.setBackgroundColor(empty ? Color.TRANSPARENT : getColor(R.color.surface));
        result.setTextSize(empty ? 16 : 12);
        result.setGravity(empty ? Gravity.CENTER : Gravity.CENTER_VERTICAL);
        result.setLineSpacing(Ui.dp(this, empty ? 12 : 2), 1f);
        if (empty) {
            android.graphics.drawable.Drawable icon = getDrawable(R.drawable.ic_empty_conversations);
            int iconSize = Ui.dp(this, 128);
            icon.setBounds(0, 0, iconSize, iconSize);
            result.setCompoundDrawables(null, icon, null, null);
            result.setCompoundDrawablePadding(Ui.dp(this, 16));
        } else {
            result.setCompoundDrawables(null, null, null, null);
            result.setCompoundDrawablePadding(0);
        }
        result.setText(message);
        result.setContentDescription(null);
        setChatListResultExpanded(result, empty);
        result.setVisibility(View.VISIBLE);
    }

    private void setChatListResultExpanded(TextView result, boolean expanded) {
        if (!(result.getParent() instanceof FrameLayout)) return;
        FrameLayout container = (FrameLayout) result.getParent();
        if (container.getLayoutParams() instanceof LinearLayout.LayoutParams) {
            LinearLayout.LayoutParams params = (LinearLayout.LayoutParams) container.getLayoutParams();
            params.height = expanded ? 0 : ViewGroup.LayoutParams.WRAP_CONTENT;
            params.weight = expanded ? 1f : 0f;
            container.setLayoutParams(params);
        }
        if (result.getLayoutParams() instanceof FrameLayout.LayoutParams) {
            FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) result.getLayoutParams();
            params.gravity = expanded ? Gravity.CENTER : Gravity.TOP;
            result.setLayoutParams(params);
        }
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
            if (!isGroup && conversation.latestSequence <= 0) continue;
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
            if (normalizedQuery.isEmpty()) {
                showChatListResult(result, "Hiện chưa có đoạn chat nào", true);
            } else {
                showChatListResult(result, "Không tìm thấy đoạn chat phù hợp.", false);
            }
            return;
        }

        result.setVisibility(View.GONE);
        setChatListResultExpanded(result, false);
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
        binding.row.setOnLongClickListener(view -> {
            showConversationActions(conversation);
            return true;
        });
        return binding;
    }

    private void showConversationActions(Models.Conversation conversation) {
        String accountId = currentAccountId();
        if (accountId == null) return;
        boolean muted = conversation.settings.notificationsMuted();
        new AlertDialog.Builder(this)
                .setTitle(conversationRowTitle(conversation))
                .setItems(new String[] {muted ? "Bật thông báo" : "Tắt thông báo", "Xóa cuộc trò chuyện"},
                        (dialog, action) -> {
                            if (!accountId.equals(currentAccountId())) return;
                            if (action == 0) {
                                updateConversationSettings(accountId, conversation.id, !muted, null);
                            } else {
                                confirmClearConversation(accountId, conversation);
                            }
                        })
                .show();
    }

    private void confirmClearConversation(String accountId, Models.Conversation conversation) {
        new AlertDialog.Builder(this)
                .setTitle("Xóa cuộc trò chuyện?")
                .setMessage("Lịch sử hiện tại sẽ bị xóa khỏi tài khoản của bạn. Cuộc trò chuyện sẽ xuất hiện lại khi có tin nhắn mới.")
                .setNegativeButton("Hủy", null)
                .setPositiveButton("Xóa", (dialog, which) ->
                        updateConversationSettings(accountId, conversation.id, null, conversation.latestSequence))
                .show();
    }

    private void updateConversationSettings(String accountId, UUID conversationId, Boolean muted, Long clearThrough) {
        if (!accountId.equals(currentAccountId()) || !requireNetworkForAction()) return;
        chatRepository.updateConversationSettings(accountId, conversationId, muted, clearThrough,
                new ChatRepository.Callback<>() {
                    @Override public void onSuccess(Models.ConversationSettings settings) {
                        if (!accountId.equals(currentAccountId())) return;
                        if (clearThrough != null) {
                            if (selectedConversation != null && conversationId.equals(selectedConversation.id)) {
                                showHome(Tab.CHATS);
                            }
                            showToast("Đã xóa cuộc trò chuyện ở phía bạn.");
                        } else {
                            showToast(settings.notificationsMuted() ? "Đã tắt thông báo." : "Đã bật thông báo.");
                        }
                    }

                    @Override public void onFailure(Exception failure) {
                        if (accountId.equals(currentAccountId())) {
                            showHomeActionFailure(failure, clearThrough != null
                                    ? "Không thể xóa cuộc trò chuyện. Hãy thử lại."
                                    : "Không thể đổi thông báo. Hãy thử lại.");
                        }
                    }
                });
    }

    private HomeConversationRowBinding createConversationRow() {
        LinearLayout row = Ui.row(this, 0);
        applyHomeRowInteraction(row);
        row.setPadding(Ui.dp(this, 20), Ui.dp(this, 12), Ui.dp(this, 16), Ui.dp(this, 12));
        row.setMinimumHeight(Ui.dp(this, 84));

        HomeListAvatar marker = homeListAvatar("");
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

        ImageView muteIndicator = new ImageView(this);
        muteIndicator.setImageResource(R.drawable.ic_notification_off);
        muteIndicator.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        LinearLayout.LayoutParams muteParams = new LinearLayout.LayoutParams(Ui.dp(this, 24), Ui.dp(this, 24));
        muteParams.setMarginStart(Ui.dp(this, 8));
        row.addView(muteIndicator, muteParams);

        TextView unreadBadge = Ui.muted(this, "");
        unreadBadge.setTextColor(getColor(R.color.on_primary));
        unreadBadge.setTextSize(12);
        unreadBadge.setGravity(Gravity.CENTER);
        unreadBadge.setSingleLine(true);
        unreadBadge.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        GradientDrawable badgeBackground = new GradientDrawable();
        badgeBackground.setColor(getColor(R.color.primary));
        badgeBackground.setShape(GradientDrawable.OVAL);
        unreadBadge.setBackground(badgeBackground);
        int labelWidth = (int) Math.ceil(unreadBadge.getPaint().measureText(UNREAD_BADGE_MAX_COUNT + "+"));
        android.graphics.Paint.FontMetricsInt fontMetrics = unreadBadge.getPaint().getFontMetricsInt();
        int labelHeight = fontMetrics.bottom - fontMetrics.top;
        int badgeDiameter = Math.max(Ui.dp(this, 24), Math.max(labelWidth, labelHeight) + Ui.dp(this, 4));
        LinearLayout.LayoutParams unreadParams = new LinearLayout.LayoutParams(badgeDiameter, badgeDiameter);
        unreadParams.setMarginStart(Ui.dp(this, 8));
        row.addView(unreadBadge, unreadParams);
        return new HomeConversationRowBinding(row, marker, title, detail, muteIndicator, unreadBadge);
    }

    private void bindConversationRow(HomeConversationRowBinding binding, Models.Conversation conversation) {
        String conversationName = conversationRowTitle(conversation);
        UUID peerUserId = directConversationPeer(conversation);
        if ("GROUP".equals(conversation.type)) {
            binding.marker.showResource(GroupAvatarCatalog.drawableFor(conversation.groupAvatarId));
        } else if (peerUserId == null) {
            binding.marker.clearPeerBinding(conversationName);
        } else {
            bindPeerAvatar(binding.marker, peerUserId, conversationName);
        }
        binding.title.setText(conversationName);
        boolean muted = conversation.settings.notificationsMuted();
        long unread = conversation.unreadCount;
        binding.muteIndicator.setVisibility(muted ? View.VISIBLE : View.GONE);
        binding.unreadBadge.setVisibility(unread > 0 ? View.VISIBLE : View.GONE);
        if (unread > 0) {
            binding.unreadBadge.setText(unread > UNREAD_BADGE_MAX_COUNT ? UNREAD_BADGE_MAX_COUNT + "+" : Long.toString(unread));
        }
        String unreadState = unread > 0 ? unread + " tin chưa đọc" : null;
        binding.row.setStateDescription(muted
                ? unreadState == null ? "Đã tắt thông báo" : unreadState + ". Đã tắt thông báo"
                : unreadState);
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
                setConversationPreview(binding, conversationName, "");
            }
            return;
        }

        String messageKey = latest.id + ":" + latest.clientMessageId + ":" + latest.sequenceNumber + ":" + latest.recalledAt;
        if (messageKey.equals(binding.previewMessageKey)) {
            if (messageKey.equals(binding.resolvedPreviewMessageKey) || binding.previewRequestPending) return;
        } else {
            binding.previewMessageKey = messageKey;
            binding.resolvedPreviewMessageKey = null;
            binding.previewSequence = latest.sequenceNumber;
            binding.previewRequestPending = false;
            binding.previewGeneration++;
            setConversationPreview(binding, conversationName, "");
        }

        if (latest.isRecalled()) {
            binding.resolvedPreviewMessageKey = messageKey;
            setConversationPreview(binding, conversationName, MESSAGE_RECALLED_TEXT);
            return;
        }
        if (latest.callHistory != null) {
            binding.resolvedPreviewMessageKey = messageKey;
            setConversationPreview(binding, conversationName, callHistoryTitle(latest.callHistory, isOwnMessage(latest)));
            return;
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

    private UUID directConversationPeer(Models.Conversation conversation) {
        if (conversation == null || !"DIRECT".equals(conversation.type) || session == null) return null;
        for (UUID memberId : conversation.memberUserIds) {
            if (memberId != null && !session.userId().equals(memberId)) return memberId;
        }
        return null;
    }

    private void bindLatestMessagePreview(Models.Conversation conversation,
            HomeConversationRowBinding binding, Models.WireMessage latest,
            String messageKey, long previewGeneration) {
        conversationKeys.keyForId(conversation.id, latest.keyId, identity, new ApiClient.Callback<>() {
            @Override public void onSuccess(byte[] key) {
                cryptoIo.execute(() -> decryptAndShowLatestMessage(conversation, binding, latest, messageKey, previewGeneration, key));
            }
            @Override public void onFailure(ApiClient.ApiFailure failure) {
                showUnavailableConversationPreview(conversation, binding, messageKey, previewGeneration);
            }
        });
    }

    private void decryptAndShowLatestMessage(Models.Conversation conversation,
            HomeConversationRowBinding binding, Models.WireMessage latest, String messageKey,
            long previewGeneration, byte[] conversationKey) {
        String summary;
        try {
            String plaintext = decryptChatPacket(conversation.id, latest, conversationKey);
            Models.AttachmentReference previewAttachment = "ATTACHMENT".equals(latest.packetKind)
                    ? attachmentMeta(plaintext, latest) : null;
            String mediaSummary = null;
            if (previewAttachment != null) {
                if (isVideoAttachment(previewAttachment)) {
                    mediaSummary = "Đã gửi video";
                } else if (isImageAttachment(previewAttachment)) {
                    mediaSummary = "Đã gửi ảnh";
                }
            }
            summary = (mediaSummary != null ? mediaSummary
                    : latestMessagePreviewText(latest, plaintext, previewAttachment))
                    .replace('\n', ' ').replace('\r', ' ').trim();
            if (summary.isEmpty()) summary = "Tin nhắn trống";
            if (session != null && session.userId().equals(latest.senderUserId)) {
                summary = "Bạn: " + summary;
            } else if (mediaSummary == null && "GROUP".equals(conversation.type)) {
                String senderName = latest.senderUserId == null
                        ? null : conversation.memberDisplayNames.get(latest.senderUserId);
                if (senderName == null || senderName.isBlank()) senderName = "Thành viên";
                summary = senderName + ": " + summary;
            }
        } catch (Exception exception) {
            summary = "Tin nhắn chưa thể hiển thị";
        } finally {
            if (conversationKey != null) java.util.Arrays.fill(conversationKey, (byte) 0);
        }
        String finalSummary = summary;
        runOnUiThread(() -> {
            HomeConversationRowBinding current = homeConversationRows.get(conversation.id.toString());
            HomeConversationRowBinding currentSearch = globalSearchConversationRows.get(conversation.id.toString());
            if ((current != binding && currentSearch != binding) || binding.previewGeneration != previewGeneration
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
            HomeConversationRowBinding currentSearch = globalSearchConversationRows.get(conversation.id.toString());
            if ((current != binding && currentSearch != binding) || binding.previewGeneration != previewGeneration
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

    private String latestMessagePreviewText(
            Models.WireMessage message, String plaintext, Models.AttachmentReference meta) {
        if (!"ATTACHMENT".equals(message.packetKind)) return plaintext;
        return meta == null ? "Đã gửi tệp" : "Đã gửi " + meta.name();
    }

    private void showFriendsPanel(LinearLayout content) {
        removeHomeDataObservers();
        content.addView(listSectionHeading("Lời mời kết bạn"), Ui.matchWidthWrap());
        LinearLayout incoming = Ui.column(this, 0);
        incoming.setBackgroundColor(getColor(R.color.surface));
        content.addView(incoming, Ui.matchWidthWrap());
        content.addView(listSectionHeading("Danh sách bạn bè"), Ui.matchWidthWrap());
        LinearLayout contacts = Ui.column(this, 0);
        contacts.setBackgroundColor(getColor(R.color.surface));
        content.addView(contacts, Ui.matchWidthWrap());
        loadFriendLists(incoming, contacts);
    }

    private String searchFriendshipStatus(Models.Profile profile) {
        if (List.of("ACCEPTED", "PENDING_INCOMING", "PENDING_OUTGOING", "NONE")
                .contains(profile.friendshipStatus)) return profile.friendshipStatus;
        List<Models.Friend> friends = cachedGlobalSearchFriends != null
                ? cachedGlobalSearchFriends : cachedHomeFriends;
        if (friends != null) {
            for (Models.Friend friend : friends) {
                if (profile.id.equals(friend.userId) && "ACCEPTED".equals(friend.status)) return "ACCEPTED";
            }
        }
        List<Models.Friend> incoming = cachedGlobalSearchIncomingFriends != null
                ? cachedGlobalSearchIncomingFriends : cachedHomeIncomingFriends;
        if (incoming != null) {
            for (Models.Friend friend : incoming) {
                if (profile.id.equals(friend.userId)) return "PENDING_INCOMING";
            }
        }
        return profile.friendRequestSent ? "PENDING_OUTGOING" : "NONE";
    }

    private View profileSearchRow(Models.Profile profile, String searchQuery) {
        LinearLayout row = Ui.row(this, 0);
        row.setBackgroundColor(getColor(R.color.surface));
        applyHomeRowInteraction(row);
        row.setPadding(Ui.dp(this, 20), Ui.dp(this, 12), Ui.dp(this, 16), Ui.dp(this, 12));
        row.setMinimumHeight(Ui.dp(this, 84));
        row.setContentDescription("Xem thông tin " + profile.displayName + ", @" + profile.handle);
        row.setOnClickListener(view -> showSearchProfileDialog(profile, searchQuery));

        HomeListAvatar avatar = homeListAvatar(profile.displayName);
        if (profile.hasAvatar) bindPeerAvatar(avatar, profile.id, profile.displayName, searchQuery);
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
        row.addView(detail, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        String relationship = searchFriendshipStatus(profile);
        if ("ACCEPTED".equals(relationship) || "PENDING_INCOMING".equals(relationship)) {
            return row;
        }
        String requestKey = currentAccountId() + "_" + profile.id;
        boolean requestAlreadySent = "PENDING_OUTGOING".equals(relationship)
                || globalSearchSentFriendRequests.contains(requestKey);
        boolean requestInProgress = globalSearchPendingFriendRequests.contains(requestKey);
        Button add = friendRequestActionButton(
                requestAlreadySent ? "Đã gửi" : "Kết bạn",
                requestAlreadySent ? R.drawable.bg_friend_request_sent : R.drawable.bg_friend_request_accept);
        add.setTextColor(getColor(requestAlreadySent ? R.color.primary_dark : R.color.on_primary));
        add.setEnabled(!requestAlreadySent && !requestInProgress);
        add.setContentDescription(requestAlreadySent
                ? "Đã gửi lời mời kết bạn tới " + profile.displayName
                : "Kết bạn với " + profile.displayName);
        LinearLayout.LayoutParams addParams = new LinearLayout.LayoutParams(
                Ui.dp(this, 64), Ui.dp(this, 32));
        addParams.leftMargin = Ui.dp(this, 12);
        row.addView(add, addParams);
        add.setOnClickListener(view -> {
            if (!requireNetworkForAction()) return;
            if (!globalSearchPendingFriendRequests.add(requestKey)) return;
            add.setEnabled(false);
            api.friendAction(profile.id, "request", new ApiClient.Callback<>() {
                @Override
                public void onSuccess(Void ignored) {
                    globalSearchPendingFriendRequests.remove(requestKey);
                    globalSearchSentFriendRequests.add(requestKey);
                    add.setText("Đã gửi");
                    add.setTextColor(getColor(R.color.primary_dark));
                    add.setBackgroundResource(R.drawable.bg_friend_request_sent);
                    add.setContentDescription("Đã gửi lời mời kết bạn tới " + profile.displayName);
                    showToast("Đã gửi lời mời kết bạn");
                    refreshFriendshipCache();
                    if (homeSearchResults != null && searchQuery.equals(globalUserSearchQuery.trim())) {
                        scheduleUserSearch(searchQuery, homeSearchResults, 0);
                    }
                }

                @Override
                public void onFailure(ApiClient.ApiFailure failure) {
                    globalSearchPendingFriendRequests.remove(requestKey);
                    add.setEnabled(true);
                    showFailureToast(failure);
                    handleAuthFailure(failure);
                    refreshVisibleGlobalSearchCacheResults();
                }
            });
        });
        return row;
    }

    private void showSearchProfileDialog(Models.Profile candidate, String searchQuery) {
        showPersonProfileDialog(candidate.id, candidate.displayName, searchQuery);
    }

    private static final class SearchProfileFields {
        final TextView name;
        final TextView birthDate;
        final TextView gender;
        final TextView hint;

        SearchProfileFields(TextView name, TextView birthDate, TextView gender, TextView hint) {
            this.name = name;
            this.birthDate = birthDate;
            this.gender = gender;
            this.hint = hint;
        }
    }

    private void showPersonProfileDialog(UUID userId, String displayName, String searchQuery) {
        showPersonProfileDialog(userId, displayName, searchQuery, null);
    }

    private void showPersonProfileDialog(UUID userId, String displayName, String searchQuery, UUID groupId) {
        String accountId = currentAccountId();
        if (accountId == null || userId == null || (searchQuery != null && searchQuery.length() < 2)) return;
        ScrollView scroll = new ScrollView(this);
        hideScrollbars(scroll);
        GradientDrawable background = new GradientDrawable();
        background.setColor(getColor(R.color.surface));
        background.setCornerRadius(Ui.dp(this, 4));
        scroll.setBackground(background);
        scroll.setClipToOutline(true);

        LinearLayout card = Ui.column(this, 0);
        card.setPadding(Ui.dp(this, 16), Ui.dp(this, 32), Ui.dp(this, 16), Ui.dp(this, 16));
        scroll.addView(card, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        HomeListAvatar avatar = homeListAvatar(displayName);
        avatar.fallback.setTextSize(36);
        avatar.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        avatar.setContentDescription("Ảnh đại diện của " + displayName);
        LinearLayout.LayoutParams avatarParams = new LinearLayout.LayoutParams(Ui.dp(this, 128), Ui.dp(this, 128));
        avatarParams.gravity = Gravity.CENTER_HORIZONTAL;
        avatarParams.bottomMargin = Ui.dp(this, 32);
        card.addView(avatar, avatarParams);

        LinearLayout details = Ui.column(this, 0);
        TextView hint = Ui.muted(this, "Kết bạn để nhắn tin.");
        hint.setVisibility(View.INVISIBLE);
        SearchProfileFields fields = createSearchProfileFields(details, hint);
        card.addView(details, Ui.matchWidthWrap());
        FrameLayout spacing = new FrameLayout(this);
        spacing.addView(hint, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER_VERTICAL));
        card.addView(spacing, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 32)));
        Button message = Ui.primaryButton(this, "Nhắn tin");
        message.setBackgroundResource(R.drawable.bg_search_profile_message);
        message.setBackgroundTintList(null);
        message.setTypeface(android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL));
        message.setEnabled(false);
        LinearLayout.LayoutParams messageParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 48));
        card.addView(message, messageParams);

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setView(scroll)
                .create();
        dialog.setCancelable(true);
        dialog.setCanceledOnTouchOutside(true);
        boolean[] loading = {false};
        boolean[] loaded = {false};
        boolean[] refreshPending = {false};
        dialog.show();
        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.setLayout(Math.min(getResources().getDisplayMetrics().widthPixels - Ui.dp(this, 32),
                    Ui.dp(this, 360)), ViewGroup.LayoutParams.WRAP_CONTENT);
            window.getDecorView().setAccessibilityPaneTitle("Thông tin cá nhân");
        }
        searchProfileDialogAvatar = avatar;
        if (session != null && userId.equals(session.userId()) && ownAvatarBitmap != null && !ownAvatarBitmap.isRecycled()) {
            avatar.showBitmap(ownAvatarBitmap);
        } else {
            bindPeerAvatar(avatar, userId, displayName, searchQuery);
        }
        Runnable refresh = () -> {
            if (loading[0]) {
                refreshPending[0] = true;
                return;
            }
            requestSearchProfile(dialog, fields, message, userId, searchQuery, groupId,
                    accountId, loading, loaded, refreshPending, false, false);
        };
        refreshOpenSearchProfile = refresh;
        dialog.setOnDismissListener(ignored -> {
            if (refreshOpenSearchProfile == refresh) refreshOpenSearchProfile = null;
            if (searchProfileDialogAvatar == avatar) searchProfileDialogAvatar = null;
        });
        message.setOnClickListener(view -> {
            if (!"ACCEPTED".equals(message.getTag()) && !requireNetworkForAction()) return;
            requestSearchProfile(dialog, fields, message, userId, searchQuery, groupId,
                    accountId, loading, loaded, refreshPending, true, true);
        });
        requestSearchProfile(dialog, fields, message, userId, searchQuery, groupId,
                accountId, loading, loaded, refreshPending, false, true);
    }

    private void requestSearchProfile(AlertDialog dialog, SearchProfileFields fields, Button message,
            UUID userId, String searchQuery, UUID groupId, String accountId, boolean[] loading, boolean[] loaded,
            boolean[] refreshPending, boolean openChat, boolean showError) {
        if (loading[0] || !dialog.isShowing() || !accountId.equals(currentAccountId())) return;
        loading[0] = true;
        boolean previouslyEnabled = message.isEnabled();
        message.setEnabled(false);
        ApiClient.Callback<Models.Profile> callback = new ApiClient.Callback<>() {
            @Override
            public void onSuccess(Models.Profile profile) {
                loading[0] = false;
                if (!dialog.isShowing() || !accountId.equals(currentAccountId())) return;
                if (refreshPending[0]) {
                    refreshPending[0] = false;
                    requestSearchProfile(dialog, fields, message, userId, searchQuery, groupId,
                            accountId, loading, loaded, refreshPending, openChat, showError);
                    return;
                }
                loaded[0] = true;
                renderSearchProfileDetails(fields, message, profile);
                if (!openChat) return;
                if ("PENDING_INCOMING".equals(profile.friendshipStatus)) {
                    showToast("Xem lời mời trong tab Bạn bè.");
                    return;
                }
                if ("NONE".equals(profile.friendshipStatus)) {
                    if (!requireNetworkForAction()) {
                        message.setEnabled(previouslyEnabled);
                        return;
                    }
                    message.setEnabled(false);
                    api.friendAction(userId, "request", new ApiClient.Callback<>() {
                        @Override public void onSuccess(Void ignored) {
                            if (!accountId.equals(currentAccountId())) return;
                            if (dialog.isShowing()) {
                                message.setText("Đã gửi");
                                message.setEnabled(false);
                            }
                            refreshFriendshipCache();
                            showToast("Đã gửi lời mời kết bạn.");
                            if (searchQuery != null && homeSearchResults != null
                                    && searchQuery.equals(globalUserSearchQuery.trim())) {
                                scheduleUserSearch(searchQuery, homeSearchResults, 0);
                            }
                        }

                        @Override public void onFailure(ApiClient.ApiFailure failure) {
                            if (!accountId.equals(currentAccountId())) return;
                            if (dialog.isShowing()) message.setEnabled(true);
                            showFailureToast(failure);
                            handleAuthFailure(failure);
                        }
                    });
                    return;
                }
                if (!"ACCEPTED".equals(profile.friendshipStatus)) {
                    return;
                }
                dialog.dismiss();
                openChatWithFriend(new Models.Friend(
                        profile.id, profile.handle, profile.displayName, "ACCEPTED", false));
            }

            @Override
            public void onFailure(ApiClient.ApiFailure failure) {
                loading[0] = false;
                if (!dialog.isShowing() || !accountId.equals(currentAccountId())) return;
                if (refreshPending[0]) {
                    refreshPending[0] = false;
                    requestSearchProfile(dialog, fields, message, userId, searchQuery, groupId,
                            accountId, loading, loaded, refreshPending, openChat, showError);
                    return;
                }
                if (!loaded[0] || failure.httpStatus() == 404) dialog.dismiss();
                else message.setEnabled(previouslyEnabled);
                if (!loaded[0] || showError || failure.httpStatus() == 404) showFailureToast(failure);
                handleAuthFailure(failure);
            }
        };
        if (groupId != null) api.groupMemberProfile(groupId, userId, callback);
        else if (searchQuery == null) api.contactUserProfile(userId, callback);
        else api.searchUserProfile(userId, searchQuery, callback);
    }

    private SearchProfileFields createSearchProfileFields(LinearLayout details, TextView hint) {
        TextView name = searchProfileInfoValue("", true);
        TextView birthDate = searchProfileInfoValue("", false);
        TextView gender = searchProfileInfoValue("", false);
        name.setText("");
        birthDate.setText("");
        gender.setText("");
        details.addView(searchProfileInfoRow("Tên", name), Ui.matchWidthWrap());
        details.addView(searchProfileInfoRow("Ngày sinh", birthDate), Ui.matchWidthWrap());
        details.addView(searchProfileInfoRow("Giới tính", gender), Ui.matchWidthWrap());
        return new SearchProfileFields(name, birthDate, gender, hint);
    }

    private void renderSearchProfileDetails(SearchProfileFields fields, Button message, Models.Profile profile) {
        fields.name.setText(profile.displayName == null || profile.displayName.isBlank()
                ? "Chưa cập nhật" : profile.displayName);
        fields.birthDate.setText(profileBirthDateLabel(profile.birthDate));
        fields.gender.setText(genderLabel(profile.gender));
        boolean own = session != null && session.userId().equals(profile.id);
        boolean accepted = "ACCEPTED".equals(profile.friendshipStatus);
        boolean sent = "PENDING_OUTGOING".equals(profile.friendshipStatus);
        message.setTag(profile.friendshipStatus);
        message.setText(own || accepted ? "Nhắn tin" : sent ? "Đã gửi" : "Kết bạn");
        message.setEnabled(!own && !sent);
        fields.hint.setVisibility(View.INVISIBLE);
    }

    private View searchProfileInfoRow(String label, String value, boolean emphasizeValue) {
        return searchProfileInfoRow(label, searchProfileInfoValue(value, emphasizeValue));
    }

    private TextView searchProfileInfoValue(String value, boolean emphasizeValue) {
        TextView valueView = Ui.body(this, value == null || value.isBlank() ? "Chưa cập nhật" : value);
        valueView.setTextSize(16);
        valueView.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        valueView.setMaxLines(1);
        valueView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        if (emphasizeValue) {
            valueView.setTypeface(android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL));
        }
        return valueView;
    }

    private View searchProfileInfoRow(String label, TextView valueView) {
        LinearLayout column = Ui.column(this, 0);
        LinearLayout row = Ui.row(this, 12);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(Ui.dp(this, 48));
        TextView labelView = Ui.muted(this, label);
        labelView.setTextSize(16);
        row.addView(labelView, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        row.addView(valueView, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.5f));
        column.addView(row, Ui.matchWidthWrap());
        addProfileDivider(column);
        return column;
    }

    private void loadFriendLists(LinearLayout incoming, LinearLayout contacts) {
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
                return;
            }
            String emptyMessage;
            if (homeSyncLastFailed) {
                emptyMessage = incoming
                        ? "Chưa có lời mời nào được lưu trên thiết bị."
                        : "Chưa có bạn bè nào được lưu trên thiết bị.";
            } else {
                emptyMessage = incoming ? "Hiện chưa có lời mời kết bạn" : "Hiện chưa có bạn bè";
            }
            TextView emptyState = homeListState(emptyMessage);
            emptyState.setMinHeight(Ui.dp(this, 64));
            emptyState.setTextSize(16);
            emptyState.setBackgroundColor(getColor(R.color.canvas));
            emptyState.setGravity(Gravity.CENTER);
            target.addView(emptyState, Ui.matchWidthWrap());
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
        chatRepository.disableOutboxRecovery(accountId);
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
        chatRepository.retryConversationReads(accountId);
        chatRepository.syncAccount(accountId, new ChatRepository.Callback<>() {
            @Override
            public void onSuccess(Void ignored) {
                syncRecentConversationMessages(accountId);
                finishHomeSyncAttempt(accountId, null);
            }

            @Override
            public void onFailure(Exception failure) {
                finishHomeSyncAttempt(accountId, failure);
            }
        });
    }

    private void syncRecentConversationMessages(String accountId) {
        if (!networkAvailable || !accountId.equals(currentAccountId())) return;
        long requestGeneration = ++recentConversationSyncGeneration;
        chatRepository.syncConversations(accountId, new ChatRepository.Callback<>() {
            @Override public void onSuccess(List<Models.Conversation> conversations) {
                if (requestGeneration != recentConversationSyncGeneration
                        || !accountId.equals(currentAccountId()) || conversations == null) return;
                Session activeSession = session;
                DeviceIdentityManager.DeviceIdentity activeIdentity = identity;
                for (Models.Conversation conversation : conversations) {
                    if ("GROUP".equals(conversation.type) && activeSession != null && activeIdentity != null) {
                        if (selectedConversation != null && selectedConversation.id.equals(conversation.id)) {
                            boolean justClosed = !isClosedGroup(selectedConversation) && isClosedGroup(conversation);
                            selectedConversation = conversation;
                            if (justClosed) {
                                showClosedGroupHistory();
                            }
                        }
                        if (groupMembersReturnConversation != null
                                && groupMembersReturnConversation.id.equals(conversation.id)) {
                            groupMembersReturnConversation = conversation;
                        }
                        if (groupAdditionReturnConversation != null
                                && groupAdditionReturnConversation.id.equals(conversation.id)) {
                            groupAdditionReturnConversation = conversation;
                        }
                        if (!isClosedGroup(conversation)) {
                            bootstrapGroupConversationKey(accountId, activeSession.userId(), activeIdentity, conversation);
                        }
                    }
                    chatRepository.syncConversation(accountId, conversation.id, null);
                }
            }

            @Override public void onFailure(Exception failure) {
                if (requestGeneration == recentConversationSyncGeneration
                        && accountId.equals(currentAccountId())
                        && failure instanceof ApiClient.ApiFailure apiFailure) handleAuthFailure(apiFailure);
            }
        });
    }

    private void bootstrapGroupConversationKey(String accountId, UUID userId,
            DeviceIdentityManager.DeviceIdentity activeIdentity, Models.Conversation conversation) {
        if (!conversation.keySetupRequired) return;
        conversationKeys.ensureCurrent(conversation, userId, activeIdentity, new ApiClient.Callback<>() {
            @Override public void onSuccess(ConversationKeyManager.WriteKey key) {
                key.close();
                if (accountId.equals(currentAccountId())) {
                    syncRecentConversationMessages(accountId);
                }
            }
            @Override public void onFailure(ApiClient.ApiFailure failure) {
                if (accountId.equals(currentAccountId())) handleAuthFailure(failure);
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
            showToast(homeSyncLastFailed
                    ? "Hồ sơ chưa được lưu trên thiết bị."
                    : "Không có dữ liệu hồ sơ đã lưu.");
            homeProfileContent.removeView(homeProfileLoading);
            homeProfileLoading = null;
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
        lastQueuedReadSequence = 0;
        savedVideoActions.clear();
        cancelConversationHistorySearch();
        clearReplyJump();
        if (messageActionsDialog != null) messageActionsDialog.dismiss();
        messageActionsDialog = null;
        messageActionsTarget = null;
        if (forwardPickerDialog != null) forwardPickerDialog.dismiss();
        forwardPickerDialog = null;
        dismissImageAttachment();
        dismissVideoAttachment();
        chatGalleryTarget = null;
        replyContext = null;
        replyTargetMessageId = null;
        replyPreview = null;
        closeConversationEmojiPicker();
        conversationEmojiPicker = null;
        conversationMessageInput = null;
        if (conversationRecallsSource != null && conversationRecallsObserver != null) {
            conversationRecallsSource.removeObserver(conversationRecallsObserver);
        }
        conversationRecallsSource = null;
        conversationRecallsObserver = null;
        recalledMessages.clear();
        pendingMessageRecalls.clear();
        messageReactions.clear();
        messageReactionReads.clear();
        pendingReactionRefreshes.clear();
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
        if (conversationAttachmentUploadsSource != null && conversationAttachmentUploadsObserver != null) {
            conversationAttachmentUploadsSource.removeObserver(conversationAttachmentUploadsObserver);
        }
        conversationAttachmentUploadsSource = null;
        conversationAttachmentUploadsObserver = null;
        conversationAttachmentUploads = List.of();
        pendingConversationMessages.clear();
        lastRenderedPendingCount = 0;
        conversationInitialScrollPending = false;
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
        applyHomeRowInteraction(row);
        row.setPadding(Ui.dp(this, 16), Ui.dp(this, 8), Ui.dp(this, 16), Ui.dp(this, 8));
        row.setMinimumHeight(Ui.dp(this, 84));
        row.setContentDescription("Xem thông tin " + friend.displayName + ", @" + friend.handle);
        row.setOnClickListener(view -> showPersonProfileDialog(friend.userId, friend.displayName, null));
        if (!incoming) {
            row.setOnLongClickListener(view -> {
                showFriendActions(friend);
                return true;
            });
        }

        HomeListAvatar avatar = homeListAvatar(friend.displayName);
        bindPeerAvatar(avatar, friend.userId, friend.displayName);
        LinearLayout.LayoutParams avatarParams = new LinearLayout.LayoutParams(
                Ui.dp(this, 52), Ui.dp(this, 52));
        avatarParams.rightMargin = Ui.dp(this, 16);
        row.addView(avatar, avatarParams);

        LinearLayout detail = Ui.column(this, 2);
        TextView name = Ui.titleSmall(this, friend.displayName);
        name.setTextSize(16);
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
        }
        return row;
    }

    private Button friendRequestActionButton(String label, int backgroundResource) {
        int minimumWidth = Ui.dp(this, 48);
        int minimumHeight = Ui.dp(this, 32);
        Button button = new CompactFriendRequestButton(this, minimumWidth, minimumHeight);
        button.setText(label);
        button.setTransformationMethod(null);
        button.setTypeface(android.graphics.Typeface.create(
                "sans-serif", android.graphics.Typeface.NORMAL));
        button.setTextSize(12);
        button.setTextColor(getColor(R.color.on_primary));
        button.setGravity(Gravity.CENTER);
        button.setMinWidth(minimumWidth);
        button.setMinHeight(minimumHeight);
        button.setPadding(Ui.dp(this, 4), Ui.dp(this, 4), Ui.dp(this, 4), Ui.dp(this, 4));
        button.setBackgroundResource(backgroundResource);
        return button;
    }

    private void showFriendActions(Models.Friend friend) {
        String accountId = currentAccountId();
        if (accountId == null) return;
        new AlertDialog.Builder(this)
                .setTitle(friend.displayName)
                .setItems(new String[] {"Xóa bạn bè"}, (dialog, action) -> {
                    if (!accountId.equals(currentAccountId())) return;
                    new AlertDialog.Builder(this)
                            .setTitle("Xóa " + friend.displayName + " khỏi bạn bè?")
                            .setMessage("Hai người cần kết bạn lại để tiếp tục nhắn tin riêng.")
                            .setNegativeButton("Hủy", null)
                            .setPositiveButton("Xóa", (confirm, which) -> removeFriend(accountId, friend.userId))
                            .show();
                })
                .show();
    }

    private void removeFriend(String accountId, UUID userId) {
        if (!accountId.equals(currentAccountId()) || !requireNetworkForAction()) return;
        chatRepository.removeFriend(accountId, userId, new ChatRepository.Callback<>() {
            @Override public void onSuccess(Void ignored) {
                if (accountId.equals(currentAccountId())) showToast("Đã xóa bạn bè.");
            }

            @Override public void onFailure(Exception failure) {
                if (accountId.equals(currentAccountId())) {
                    showHomeActionFailure(failure, "Không thể xóa bạn bè. Hãy thử lại.");
                }
            }
        });
    }

    private void showHomeActionFailure(Exception failure, String message) {
        if (failure instanceof ApiClient.ApiFailure apiFailure) {
            showFailureToast(apiFailure, message);
            handleAuthFailure(apiFailure);
        } else {
            showToast(message);
        }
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

    private HomeListAvatar homeListAvatar(String displayName) {
        return new HomeListAvatar(displayName);
    }

    private final class HomeListAvatar extends FrameLayout {
        private final TextView fallback;
        private final ImageView image;
        private String displayName;
        private String viewerAccountId;
        private UUID peerUserId;

        HomeListAvatar(String displayName) {
            super(MainActivity.this);
            this.displayName = displayName == null ? "" : displayName;
            setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);

            fallback = new TextView(MainActivity.this);
            fallback.setTextColor(getColor(R.color.primary_dark));
            fallback.setTextSize(16);
            fallback.setTypeface(android.graphics.Typeface.create(
                    "sans-serif-medium", android.graphics.Typeface.NORMAL));
            fallback.setGravity(Gravity.CENTER);
            fallback.setBackgroundResource(R.drawable.bg_avatar_circle);
            fallback.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            addView(fallback, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

            image = new ImageView(MainActivity.this);
            image.setScaleType(ImageView.ScaleType.CENTER_CROP);
            image.setBackgroundResource(R.drawable.bg_avatar_circle);
            image.setClipToOutline(true);
            image.setVisibility(View.GONE);
            image.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            addView(image, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            showFallback(this.displayName);
        }

        void showFallback(String name) {
            displayName = name == null ? "" : name;
            fallback.setText(homeListInitials(displayName));
            image.setImageDrawable(null);
            image.setVisibility(View.GONE);
        }

        void showBitmap(Bitmap bitmap) {
            if (bitmap == null || bitmap.isRecycled()) {
                showFallback(displayName);
                return;
            }
            image.setImageBitmap(bitmap);
            image.setVisibility(View.VISIBLE);
        }

        void showResource(int drawableResource) {
            viewerAccountId = null;
            peerUserId = null;
            avatarSearchQuery = null;
            image.setImageResource(drawableResource);
            image.setVisibility(View.VISIBLE);
        }

        void clearPeerBinding(String name) {
            viewerAccountId = null;
            peerUserId = null;
            avatarSearchQuery = null;
            showFallback(name);
        }

        private String avatarSearchQuery;
    }

    private void bindPeerAvatar(HomeListAvatar avatar, UUID peerUserId, String displayName) {
        bindPeerAvatar(avatar, peerUserId, displayName, false, null);
    }

    private void bindPeerAvatar(HomeListAvatar avatar, UUID peerUserId, String displayName, boolean forceRefresh) {
        bindPeerAvatar(avatar, peerUserId, displayName, forceRefresh, null);
    }

    private void bindPeerAvatar(HomeListAvatar avatar, UUID peerUserId, String displayName, String searchQuery) {
        bindPeerAvatar(avatar, peerUserId, displayName, false, searchQuery);
    }

    private void bindPeerAvatar(HomeListAvatar avatar, UUID peerUserId, String displayName,
            boolean forceRefresh, String searchQuery) {
        if (avatar == null) return;
        String viewerAccountId = currentAccountId();
        if (viewerAccountId == null || peerUserId == null
                || viewerAccountId.equals(peerUserId.toString()) || peerAvatarCache == null) {
            avatar.clearPeerBinding(displayName);
            return;
        }

        boolean changedPeer = !viewerAccountId.equals(avatar.viewerAccountId)
                || !peerUserId.equals(avatar.peerUserId);
        avatar.viewerAccountId = viewerAccountId;
        avatar.peerUserId = peerUserId;
        avatar.displayName = displayName == null ? "" : displayName;
        avatar.avatarSearchQuery = searchQuery;
        if (changedPeer) avatar.showFallback(displayName);

        String cacheKey = peerAvatarKey(viewerAccountId, peerUserId);
        Bitmap memory = peerAvatarBitmaps.get(cacheKey);
        if (memory != null && !memory.isRecycled()) {
            avatar.showBitmap(memory);
            requestPeerAvatar(peerUserId, viewerAccountId, forceRefresh, searchQuery);
            return;
        }

        long accountGeneration = chatRepository.generationForAccount(viewerAccountId);
        long avatarGeneration = peerAvatarCache.generationFor(viewerAccountId, peerUserId.toString());
        imagePreviewIo.execute(() -> {
            PeerAvatarCache.CachedAvatar cached = peerAvatarCache.load(viewerAccountId, peerUserId.toString());
            Bitmap decoded = cached == null ? null : decodePeerAvatar(cached.imageBytes);
            runOnUiThread(() -> {
                if (!isPeerAvatarRequestCurrent(viewerAccountId, peerUserId,
                        accountGeneration, avatarGeneration)) return;
                if (cached != null && cached.etag != null) peerAvatarEtags.put(cacheKey, cached.etag);
                if (decoded != null) {
                    peerAvatarBitmaps.put(cacheKey, decoded);
                    if (isPeerAvatarViewBound(avatar, viewerAccountId, peerUserId)) avatar.showBitmap(decoded);
                }
                if (networkAvailable) requestPeerAvatar(peerUserId, viewerAccountId, forceRefresh, searchQuery);
            });
        });
    }

    private void requestPeerAvatar(UUID peerUserId, String viewerAccountId, boolean forceRefresh) {
        requestPeerAvatar(peerUserId, viewerAccountId, forceRefresh, null);
    }

    private void requestPeerAvatar(UUID peerUserId, String viewerAccountId,
            boolean forceRefresh, String searchQuery) {
        if (!networkAvailable || peerUserId == null || viewerAccountId == null
                || !viewerAccountId.equals(currentAccountId())) return;
        String cacheKey = peerAvatarKey(viewerAccountId, peerUserId);
        if (peerAvatarRequests.contains(cacheKey)) return;
        long now = System.currentTimeMillis();
        Long lastRefresh = peerAvatarLastRefresh.get(cacheKey);
        if (!forceRefresh && lastRefresh != null && now - lastRefresh < 120_000L) return;

        peerAvatarRequests.add(cacheKey);
        peerAvatarLastRefresh.put(cacheKey, now);
        long accountGeneration = chatRepository.generationForAccount(viewerAccountId);
        long avatarGeneration = peerAvatarCache.generationFor(viewerAccountId, peerUserId.toString());
        api.peerAvatar(peerUserId, peerAvatarEtags.get(cacheKey), viewerAccountId, searchQuery,
                new ApiClient.Callback<>() {
                    @Override
                    public void onSuccess(ApiClient.PeerAvatarResponse response) {
                        peerAvatarRequests.remove(cacheKey);
                        if (response == null || !isPeerAvatarRequestCurrent(viewerAccountId, peerUserId,
                                accountGeneration, avatarGeneration)) return;
                        if (response.notModified) {
                            if (response.etag != null) peerAvatarEtags.put(cacheKey, response.etag);
                            Bitmap cached = peerAvatarBitmaps.get(cacheKey);
                            if (cached == null) {
                                peerAvatarEtags.remove(cacheKey);
                                peerAvatarLastRefresh.remove(cacheKey);
                                requestPeerAvatar(peerUserId, viewerAccountId, true, searchQuery);
                            } else {
                                refreshBoundPeerAvatarViews(peerUserId, false);
                            }
                            return;
                        }
                        imagePreviewIo.execute(() -> {
                            Bitmap decoded = decodePeerAvatar(response.imageBytes);
                            if (decoded == null) return;
                            try {
                                peerAvatarCache.store(viewerAccountId, peerUserId.toString(), response.etag,
                                        response.imageBytes, avatarGeneration);
                            } catch (Exception ignored) {
                                // Keep the in-memory image available if private cache storage is unavailable.
                            }
                            runOnUiThread(() -> {
                                if (!isPeerAvatarRequestCurrent(viewerAccountId, peerUserId,
                                        accountGeneration, avatarGeneration)) return;
                                peerAvatarEtags.put(cacheKey, response.etag);
                                peerAvatarBitmaps.put(cacheKey, decoded);
                                refreshBoundPeerAvatarViews(peerUserId, false);
                            });
                        });
                    }

                    @Override
                    public void onFailure(ApiClient.ApiFailure failure) {
                        peerAvatarRequests.remove(cacheKey);
                        if (failure.httpStatus() == 404
                                && isPeerAvatarRequestCurrent(viewerAccountId, peerUserId,
                                        accountGeneration, avatarGeneration)) {
                            clearPeerAvatar(viewerAccountId, peerUserId);
                        } else if (failure.requiresSignIn() && viewerAccountId.equals(currentAccountId())) {
                            handleAuthFailure(failure);
                        }
                    }
                });
    }

    private void clearPeerAvatar(String viewerAccountId, UUID peerUserId) {
        String cacheKey = peerAvatarKey(viewerAccountId, peerUserId);
        peerAvatarCache.clear(viewerAccountId, peerUserId.toString());
        peerAvatarBitmaps.remove(cacheKey);
        peerAvatarEtags.remove(cacheKey);
        peerAvatarLastRefresh.remove(cacheKey);
        refreshBoundPeerAvatarViews(peerUserId, false);
    }

    private void clearPeerAvatarViewer(String viewerAccountId) {
        if (viewerAccountId == null || peerAvatarCache == null) return;
        String prefix = viewerAccountId + "_";
        peerAvatarCache.clearViewer(viewerAccountId);
        for (String key : new ArrayList<>(peerAvatarBitmaps.snapshot().keySet())) {
            if (key.startsWith(prefix)) peerAvatarBitmaps.remove(key);
        }
        for (String key : new ArrayList<>(peerAvatarEtags.keySet())) {
            if (key.startsWith(prefix)) peerAvatarEtags.remove(key);
        }
        for (String key : new ArrayList<>(peerAvatarLastRefresh.keySet())) {
            if (key.startsWith(prefix)) peerAvatarLastRefresh.remove(key);
        }
        for (String key : new ArrayList<>(peerAvatarRequests)) {
            if (key.startsWith(prefix)) peerAvatarRequests.remove(key);
        }
    }

    private void refreshBoundPeerAvatarViews(UUID peerUserId, boolean forceRefresh) {
        if (root == null || session == null) return;
        String viewerAccountId = currentAccountId();
        if (viewerAccountId == null) return;
        refreshBoundPeerAvatarViews(root, viewerAccountId, peerUserId, forceRefresh);
        if (searchProfileDialogAvatar != null) {
            refreshBoundPeerAvatarViews(searchProfileDialogAvatar, viewerAccountId, peerUserId, forceRefresh);
        }
        View busyAvatar = directCalls.recipientBusyAvatar();
        if (busyAvatar != null) refreshBoundPeerAvatarViews(busyAvatar, viewerAccountId, peerUserId, forceRefresh);
    }

    private void refreshBoundPeerAvatarViews(View view, String viewerAccountId,
            UUID peerUserId, boolean forceRefresh) {
        if (view instanceof HomeListAvatar) {
            HomeListAvatar avatar = (HomeListAvatar) view;
            if (viewerAccountId.equals(avatar.viewerAccountId) && avatar.peerUserId != null
                    && (peerUserId == null || peerUserId.equals(avatar.peerUserId))) {
                String cacheKey = peerAvatarKey(viewerAccountId, avatar.peerUserId);
                Bitmap bitmap = peerAvatarBitmaps.get(cacheKey);
                if (bitmap == null || bitmap.isRecycled()) avatar.showFallback(avatar.displayName);
                else avatar.showBitmap(bitmap);
                if (forceRefresh) requestPeerAvatar(
                        avatar.peerUserId, viewerAccountId, true, avatar.avatarSearchQuery);
            }
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int index = 0; index < group.getChildCount(); index++) {
                refreshBoundPeerAvatarViews(group.getChildAt(index), viewerAccountId, peerUserId, forceRefresh);
            }
        }
    }

    private boolean isPeerAvatarRequestCurrent(String viewerAccountId, UUID peerUserId,
            long accountGeneration, long avatarGeneration) {
        return viewerAccountId != null && viewerAccountId.equals(currentAccountId())
                && chatRepository.generationForAccount(viewerAccountId) == accountGeneration
                && peerAvatarCache.generationFor(viewerAccountId, peerUserId.toString()) == avatarGeneration;
    }

    private boolean isPeerAvatarViewBound(HomeListAvatar avatar, String viewerAccountId, UUID peerUserId) {
        return avatar != null && viewerAccountId.equals(avatar.viewerAccountId)
                && peerUserId.equals(avatar.peerUserId);
    }

    private Bitmap decodePeerAvatar(byte[] bytes) {
        if (bytes == null || bytes.length == 0) return null;
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(bytes, 0, bytes.length, bounds);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = 1;
        while (bounds.outWidth / options.inSampleSize > 256
                || bounds.outHeight / options.inSampleSize > 256) {
            options.inSampleSize *= 2;
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.length, options);
    }

    private String peerAvatarKey(String viewerAccountId, UUID peerUserId) {
        return viewerAccountId + "_" + peerUserId;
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
        TextView loading = Ui.muted(this, "");
        loading.setVisibility(View.GONE);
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
            } else if (homeSyncAttemptFinished && homeProfileContent == content
                    && homeProfileLoading == loading) {
                showToast(homeSyncLastFailed
                        ? "Hồ sơ chưa được lưu trên thiết bị."
                        : "Không có dữ liệu hồ sơ đã lưu.");
                content.removeView(loading);
                homeProfileLoading = null;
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
        name.setMaxWidth(Math.max(Ui.dp(this, 1),
                getResources().getDisplayMetrics().widthPixels - Ui.dp(this, 64)));
        identityHeader.addView(name, Ui.marginTop(this, Ui.matchWidthWrap(), 12));
        content.addView(identityHeader, Ui.matchWidthWrap());
        addProfileDivider(content);

        content.addView(listSectionHeading("Tài khoản"), Ui.matchWidthWrap());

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
        accountActions.addView(profileActionRow(R.drawable.ic_devices, "Chuyển đổi thiết bị",
                "", this::beginDeviceSwitchQrChallenge), Ui.matchWidthWrap());
        addProfileDivider(accountActions);
        content.addView(accountActions, Ui.matchWidthWrap());
    }

    private void addProfileDivider(LinearLayout container) {
        View divider = new View(this);
        divider.setBackgroundColor(getColor(R.color.chat_divider));
        container.addView(divider, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 1)));
    }

    private TextView listSectionHeading(String text) {
        TextView heading = Ui.sectionTitle(this, text);
        heading.setBackgroundColor(getColor(R.color.canvas));
        heading.setPadding(Ui.dp(this, 20), Ui.dp(this, 16), Ui.dp(this, 20), Ui.dp(this, 16));
        return heading;
    }

    private View profileSecurityStatusRow(String title, String summary) {
        LinearLayout row = Ui.column(this, 4);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(Ui.dp(this, 16), Ui.dp(this, 8), Ui.dp(this, 16), Ui.dp(this, 8));
        row.setMinimumHeight(Ui.dp(this, 64));
        TextView titleView = Ui.titleSmall(this, title);
        titleView.setTextSize(16);
        titleView.setMaxLines(1);
        titleView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        row.addView(titleView, Ui.matchWidthWrap());
        TextView detail = Ui.muted(this, summary);
        detail.setMaxLines(2);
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
        row.setPadding(Ui.dp(this, 16), Ui.dp(this, 8), Ui.dp(this, 16), Ui.dp(this, 8));
        row.setMinimumHeight(Ui.dp(this, 64));
        row.setClickable(true);
        row.setFocusable(true);

        LinearLayout labels = Ui.column(this, 4);
        TextView titleView = Ui.titleSmall(this, title);
        titleView.setTextSize(16);
        titleView.setMaxLines(1);
        titleView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        labels.addView(titleView, Ui.matchWidthWrap());
        TextView detail = Ui.muted(this, summary);
        detail.setMaxLines(2);
        detail.setEllipsize(android.text.TextUtils.TruncateAt.END);
        labels.addView(detail, Ui.matchWidthWrap());
        row.addView(labels, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        row.setContentDescription(title + ". " + summary);
        row.setOnClickListener(view -> action.run());
        return row;
    }

    private View profileActionRow(int iconResource, String title, String summary, Runnable action) {
        return profileActionRow(iconResource, title, summary, action, 64, 32);
    }

    private View profileActionRow(
            int iconResource, String title, String summary, Runnable action, int minimumHeightDp) {
        return profileActionRow(iconResource, title, summary, action, minimumHeightDp, 28);
    }

    private View profileActionRow(
            int iconResource, String title, String summary, Runnable action, int minimumHeightDp, int arrowSizeSp) {
        LinearLayout row = Ui.row(this, 14);
        android.util.TypedValue selectableBackground = new android.util.TypedValue();
        if (getTheme().resolveAttribute(android.R.attr.selectableItemBackground,
                selectableBackground, true)) {
            row.setBackgroundResource(selectableBackground.resourceId);
        }
        row.setPadding(Ui.dp(this, 16), Ui.dp(this, 8), Ui.dp(this, 16), Ui.dp(this, 8));
        row.setMinimumHeight(Ui.dp(this, minimumHeightDp));
        row.setClickable(true);
        row.setFocusable(true);

        ImageView icon = new ImageView(this);
        icon.setImageResource(iconResource);
        icon.setColorFilter(getColor(R.color.primary));
        icon.setContentDescription(null);
        icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        row.addView(icon, new LinearLayout.LayoutParams(Ui.dp(this, 28), Ui.dp(this, 28)));

        LinearLayout labels = Ui.column(this, 3);
        TextView titleView = Ui.titleSmall(this, title);
        titleView.setTextSize(16);
        titleView.setMaxLines(1);
        titleView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        labels.addView(titleView, Ui.matchWidthWrap());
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
        arrow.setTextSize(arrowSizeSp);
        arrow.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        row.addView(arrow, Ui.wrap());
        row.setContentDescription(summary.isEmpty() ? title : title + ". " + summary);
        row.setOnClickListener(view -> action.run());
        return row;
    }

    private View profileLogoutActionRow() {
        LinearLayout row = Ui.row(this, 14);
        android.util.TypedValue selectableBackground = new android.util.TypedValue();
        if (getTheme().resolveAttribute(android.R.attr.selectableItemBackground,
                selectableBackground, true)) {
            row.setBackgroundResource(selectableBackground.resourceId);
        }
        row.setPadding(Ui.dp(this, 16), Ui.dp(this, 8), Ui.dp(this, 16), Ui.dp(this, 8));
        row.setMinimumHeight(Ui.dp(this, 64));
        row.setClickable(true);
        row.setFocusable(true);

        int dangerColor = getColor(R.color.danger_soft);
        ImageView icon = new ImageView(this);
        icon.setImageResource(R.drawable.ic_logout_device);
        icon.setColorFilter(dangerColor);
        icon.setContentDescription(null);
        icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        row.addView(icon, new LinearLayout.LayoutParams(Ui.dp(this, 28), Ui.dp(this, 28)));

        TextView title = Ui.titleSmall(this, "Đăng xuất khỏi thiết bị này");
        title.setTextSize(16);
        title.setTextColor(dangerColor);
        title.setMaxLines(1);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams titleParams = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        titleParams.leftMargin = Ui.dp(this, 20);
        row.addView(title, titleParams);

        TextView arrow = Ui.muted(this, "›");
        arrow.setTextSize(28);
        arrow.setTextColor(dangerColor);
        arrow.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        row.addView(arrow, Ui.wrap());
        row.setContentDescription("Đăng xuất khỏi thiết bị này");
        row.setOnClickListener(view -> confirmLogout());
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
        badgeBackground.setStroke(Ui.dp(this, 2), getColor(R.color.surface));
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
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 1));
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
        ProfileDestination previousDestination = profileDestination;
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
        if (previousDestination == ProfileDestination.DEVICE_SYNC_QR
                && destination != ProfileDestination.DEVICE_SYNC_QR) {
            discardDeviceSwitchQrBitmap();
        }
        if (isDeviceSwitchSourceDestination(previousDestination)
                && !isDeviceSwitchSourceDestination(destination) && !sourceQrWaitingInBackground) {
            clearSourceDeviceSwitchQr();
        }
        if (previousDestination == ProfileDestination.CHANGE_PASSWORD && destination != previousDestination) {
            clearPasswordChangeChallenge(true);
        }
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
        title.setMaxLines(1);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        toolbar.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        final ProfileSaveControl toolbarSave = isProfileFieldEditor(destination)
                || destination == ProfileDestination.UPDATE_PHONE
                ? new ProfileSaveControl() : null;
        Runnable[] saveAction = {null};
        if (toolbarSave != null) {
            LinearLayout.LayoutParams saveParams = new LinearLayout.LayoutParams(Ui.dp(this, 48), Ui.dp(this, 48));
            saveParams.setMarginEnd(Ui.dp(this, 8));
            toolbar.addView(toolbarSave, saveParams);
            toolbarSave.button.setOnClickListener(view -> {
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
                || destination == ProfileDestination.DEVICES
                || destination == ProfileDestination.DEVICE_SYNC;
        boolean flatProfileEditorPage = isProfileFieldEditor(destination)
                || destination == ProfileDestination.UPDATE_PHONE
                || destination == ProfileDestination.CHANGE_PASSWORD
                || isTotpDestination(destination)
                || destination == ProfileDestination.DEVICE_SYNC_OTP
                || destination == ProfileDestination.DEVICE_SYNC_CONFIRMATION
                || destination == ProfileDestination.DEVICE_SYNC_QR;
        scroll.setFillViewport(flatProfileEditorPage);
        LinearLayout content = Ui.column(this, fullWidthProfilePage || flatProfileEditorPage ? 0 : 10);
        if (fullWidthProfilePage) {
            content.setBackgroundColor(getColor(R.color.canvas));
            content.setPadding(0, 0, 0, Ui.dp(this, 24));
        } else if (flatProfileEditorPage) {
            boolean paddedDevicePage = destination == ProfileDestination.DEVICE_SYNC_CONFIRMATION
                    || destination == ProfileDestination.DEVICE_SYNC_QR;
            content.setBackgroundColor(getColor(paddedDevicePage ? R.color.surface : R.color.canvas));
            if (paddedDevicePage) {
                int inset = Ui.dp(this, destination == ProfileDestination.DEVICE_SYNC_QR ? 16 : 20);
                content.setPadding(inset, inset, inset, inset);
            } else {
                content.setPadding(0, 0, 0, Ui.dp(this, 24));
            }
        } else {
            content.setPadding(Ui.dp(this, 16), 0, Ui.dp(this, 16), Ui.dp(this, 24));
        }
        scroll.addView(content, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                destination == ProfileDestination.DEVICE_SYNC_CONFIRMATION
                        || destination == ProfileDestination.DEVICE_SYNC_QR
                        ? ViewGroup.LayoutParams.MATCH_PARENT : ViewGroup.LayoutParams.WRAP_CONTENT));
        shell.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        root.addView(shell, Ui.match());
        finishScreenSwap(swap);

        if (destination == ProfileDestination.DEVICES) {
            renderPendingDeviceSyncRequests(content);
        } else if (destination == ProfileDestination.DEVICE_SYNC
                || destination == ProfileDestination.DEVICE_SYNC_OTP) {
            renderDeviceSwitchOtp(content);
        } else if (destination == ProfileDestination.DEVICE_SYNC_CONFIRMATION) {
            renderDeviceSyncConfirmation(content);
        } else if (destination == ProfileDestination.DEVICE_SYNC_QR) {
            renderDeviceSwitchQr(content);
        } else if (destination == ProfileDestination.DEVICE_SESSIONS) {
            renderDeviceSessions(content, false);
        } else if (destination == ProfileDestination.CHANGE_PASSWORD) {
            renderChangePasswordPage(content);
        } else if (destination == ProfileDestination.TOTP_SETUP_INTRO) {
            renderTotpSetupIntro(content);
        } else if (destination == ProfileDestination.TOTP_SETUP_QR) {
            renderTotpSetupQr(content);
        } else if (destination == ProfileDestination.TOTP_SETUP_OTP) {
            renderTotpSetupOtp(content);
        } else if (destination == ProfileDestination.TOTP_DISABLE) {
            renderTotpDisable(content);
        } else {
            String accountId = currentAccountId();
            if (accountId == null) {
                showToast("Hồ sơ chưa có trên thiết bị.");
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
                        showToast("Không thể tải hồ sơ lúc này.");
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
            Models.Profile loaded, ProfileSaveControl toolbarSave, Runnable[] saveAction) {
        if (destination == ProfileDestination.PERSONAL_INFO) {
            renderPersonalInformation(content, loaded);
        } else if (destination == ProfileDestination.ACCOUNT_SECURITY) {
            renderAccountSecurity(content, loaded);
        } else if (destination == ProfileDestination.UPDATE_PHONE) {
            renderPhoneUpdatePage(content, loaded, toolbarSave, saveAction);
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
            case ACCOUNT_SECURITY -> "Tài khoản và bảo mật";
            case CHANGE_PASSWORD -> "Đổi mật khẩu";
            case TOTP_SETUP_INTRO -> "Xác thực 2 bước";
            case TOTP_SETUP_QR -> "Quét mã thiết lập";
            case TOTP_SETUP_OTP -> "Xác minh ứng dụng";
            case TOTP_DISABLE -> "Xác thực 2 bước";
            case DEVICES -> "Chuyển đổi thiết bị";
            case DEVICE_SESSIONS -> "Thiết bị đang đăng nhập";
            case DEVICE_SYNC -> "Chuyển đổi thiết bị";
            case DEVICE_SYNC_OTP -> "Chuyển đổi thiết bị";
            case DEVICE_SYNC_PREPARING, DEVICE_SYNC_PROGRESS -> "Chuyển đổi thiết bị";
            case DEVICE_SYNC_CONFIRMATION -> "Chuyển đổi thiết bị";
            case DEVICE_SYNC_QR -> "Chuyển đổi thiết bị";
            case OVERVIEW -> "Hồ sơ";
        };
    }

    private final class ProfileSaveControl extends FrameLayout {
        final ImageButton button;
        final ProgressBar progress;

        ProfileSaveControl() {
            super(MainActivity.this);
            button = new ImageButton(MainActivity.this);
            button.setImageResource(R.drawable.ic_save_check);
            button.setScaleType(ImageView.ScaleType.CENTER);
            button.setPadding(0, 0, 0, 0);
            button.setContentDescription("Lưu thay đổi");
            android.util.TypedValue selectableBackground = new android.util.TypedValue();
            if (getTheme().resolveAttribute(android.R.attr.selectableItemBackgroundBorderless,
                    selectableBackground, true)) {
                button.setBackgroundResource(selectableBackground.resourceId);
            } else {
                button.setBackgroundColor(Color.TRANSPARENT);
            }
            addView(button, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

            progress = new ProgressBar(MainActivity.this, null, android.R.attr.progressBarStyleSmall);
            progress.setIndeterminateTintList(android.content.res.ColorStateList.valueOf(Color.WHITE));
            progress.setContentDescription("Đang lưu");
            progress.setVisibility(View.GONE);
            addView(progress, new FrameLayout.LayoutParams(Ui.dp(MainActivity.this, 24),
                    Ui.dp(MainActivity.this, 24), Gravity.CENTER));
            setReady(false);
        }

        void setReady(boolean ready) {
            button.setEnabled(ready);
            button.setAlpha(ready ? 1f : 0.5f);
        }

        void setLoading(boolean loading) {
            setReady(!loading);
            button.setVisibility(loading ? View.INVISIBLE : View.VISIBLE);
            progress.setVisibility(loading ? View.VISIBLE : View.GONE);
        }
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
            case UPDATE_PHONE -> phoneUpdateReturnDestination;
            case CHANGE_PASSWORD, DEVICE_SESSIONS, DEVICE_SYNC, DEVICE_SYNC_OTP,
                    DEVICE_SYNC_PREPARING, DEVICE_SYNC_PROGRESS -> ProfileDestination.ACCOUNT_SECURITY;
            case DEVICE_SYNC_CONFIRMATION -> ProfileDestination.DEVICE_SYNC;
            case DEVICE_SYNC_QR -> ProfileDestination.DEVICE_SYNC_CONFIRMATION;
            case TOTP_SETUP_INTRO, TOTP_DISABLE -> ProfileDestination.ACCOUNT_SECURITY;
            case TOTP_SETUP_QR -> ProfileDestination.TOTP_SETUP_INTRO;
            case TOTP_SETUP_OTP -> ProfileDestination.TOTP_SETUP_QR;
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
        if (profileDestination == ProfileDestination.TOTP_SETUP_INTRO && setupTotpSecret != null) {
            cancelPendingTotpSetup();
            returnToProfileDestination(ProfileDestination.ACCOUNT_SECURITY);
            return;
        }
        if (isDeviceSwitchSourceDestination(profileDestination)) {
            returnToProfileDestination(sourceQrReturnDestination);
            return;
        }
        ProfileDestination previous = profileDestinationHistory.isEmpty()
                ? profileBackDestination(profileDestination)
                : profileDestinationHistory.pop();
        if (profileDestination == ProfileDestination.DEVICE_SYNC_CONFIRMATION) {
            selectedPendingDeviceSync = null;
        }
        showProfileDestination(previous, ScreenDirection.BACK);
    }

    private void cancelPendingTotpSetup() {
        boolean hasPendingSetup = setupTotpSecret != null;
        setupTotpSecret = null;
        setupTotpProvisioningUri = null;
        if (hasPendingSetup && api != null) api.cancelTotpSetup(new ApiClient.Callback<>() {
            @Override public void onSuccess(Void ignored) { }
            @Override public void onFailure(ApiClient.ApiFailure failure) { }
        });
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

    private boolean isTotpDestination(ProfileDestination destination) {
        return destination == ProfileDestination.TOTP_SETUP_INTRO
                || destination == ProfileDestination.TOTP_SETUP_QR
                || destination == ProfileDestination.TOTP_SETUP_OTP
                || destination == ProfileDestination.TOTP_DISABLE;
    }

    private boolean isDeviceSwitchSourceDestination(ProfileDestination destination) {
        return destination == ProfileDestination.DEVICE_SYNC || destination == ProfileDestination.DEVICE_SYNC_OTP
                || destination == ProfileDestination.DEVICE_SYNC_QR || destination == ProfileDestination.DEVICE_SYNC_PREPARING
                || destination == ProfileDestination.DEVICE_SYNC_PROGRESS;
    }

    private void renderPersonalInformation(LinearLayout content, Models.Profile loaded) {
        FrameLayout avatar = createProfileAvatar(loaded, 128);
        LinearLayout hero = Ui.column(this, 0);
        hero.setBackgroundColor(getColor(R.color.surface));
        hero.setGravity(Gravity.CENTER_HORIZONTAL);
        hero.setPadding(Ui.dp(this, 16), Ui.dp(this, 20), Ui.dp(this, 16), Ui.dp(this, 20));
        hero.addView(avatar, new LinearLayout.LayoutParams(Ui.dp(this, 128), Ui.dp(this, 128)));
        TextView name = Ui.titleSmall(this, loaded.displayName);
        name.setTextSize(24);
        name.setGravity(Gravity.CENTER);
        name.setMaxLines(1);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams nameParams = Ui.matchWidthWrap();
        nameParams.topMargin = Ui.dp(this, 8);
        hero.addView(name, nameParams);
        content.addView(hero, Ui.matchWidthWrap());

        LinearLayout details = Ui.column(this, 0);
        details.setBackgroundColor(getColor(R.color.surface));
        LinearLayout.LayoutParams detailsParams = Ui.matchWidthWrap();
        detailsParams.topMargin = Ui.dp(this, 16);
        content.addView(details, detailsParams);
        details.addView(personalInfoRow("Tên hiển thị", loaded.displayName, true, 1,
                () -> navigateToProfileDestination(ProfileDestination.EDIT_DISPLAY_NAME)), Ui.matchWidthWrap());
        details.addView(personalInfoRow("Username", "@" + loaded.handle, true, 1, null), Ui.matchWidthWrap());
        details.addView(personalInfoRow("Email", loaded.email, true, 1, null), Ui.matchWidthWrap());
        String phoneValue = loaded.phoneE164.isBlank() ? "Chưa cập nhật" : loaded.phoneE164;
        details.addView(personalInfoRow("Số điện thoại", phoneValue, true, 1, () -> {
            phoneUpdateReturnDestination = ProfileDestination.PERSONAL_INFO;
            navigateToProfileDestination(ProfileDestination.UPDATE_PHONE);
        }), Ui.matchWidthWrap());
        details.addView(personalInfoRow("Ngày sinh", profileBirthDateLabel(loaded.birthDate), true, 1,
                () -> navigateToProfileDestination(ProfileDestination.EDIT_BIRTH_DATE)), Ui.matchWidthWrap());
        details.addView(personalInfoRow("Giới tính", genderLabel(loaded.gender), true, 1,
                () -> navigateToProfileDestination(ProfileDestination.EDIT_GENDER)), Ui.matchWidthWrap());
        details.addView(personalInfoBioRow(loaded.bio,
                () -> navigateToProfileDestination(ProfileDestination.EDIT_BIO)), Ui.matchWidthWrap());
    }

    private View personalInfoRow(String label, String value, boolean showDivider, int maxValueLines, Runnable action) {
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
        row.setPadding(Ui.dp(this, 16), Ui.dp(this, 8), Ui.dp(this, 16), Ui.dp(this, 8));
        row.setMinimumHeight(Ui.dp(this, 64));
        TextView labelView = Ui.muted(this, label);
        labelView.setTextSize(16);
        row.addView(labelView, new LinearLayout.LayoutParams(Ui.dp(this, 128), ViewGroup.LayoutParams.WRAP_CONTENT));
        TextView valueView = Ui.body(this, value == null || value.isBlank() ? "Chưa cập nhật" : value);
        valueView.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        valueView.setMaxLines(maxValueLines);
        valueView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        row.addView(valueView, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        column.addView(row, Ui.matchWidthWrap());
        if (showDivider) addProfileDivider(column);
        return column;
    }

    private View personalInfoBioRow(String bio, Runnable action) {
        LinearLayout section = Ui.column(this, 0);
        section.setBackgroundColor(getColor(R.color.surface));
        section.setPadding(Ui.dp(this, 16), Ui.dp(this, 8), Ui.dp(this, 16), Ui.dp(this, 8));
        section.setMinimumHeight(Ui.dp(this, 64));
        if (action != null) {
            android.util.TypedValue selectableBackground = new android.util.TypedValue();
            if (getTheme().resolveAttribute(android.R.attr.selectableItemBackground,
                    selectableBackground, true)) {
                section.setBackgroundResource(selectableBackground.resourceId);
            }
            section.setClickable(true);
            section.setFocusable(true);
            section.setOnClickListener(view -> action.run());
        }

        TextView label = Ui.body(this, "Giới thiệu");
        label.setTextColor(getColor(R.color.muted_ink));
        section.addView(label, Ui.matchWidthWrap());

        TextView value = Ui.body(this, bio == null || bio.isBlank() ? "Chưa cập nhật" : bio);
        value.setGravity(Gravity.TOP | Gravity.START);
        value.setMinLines(4);
        value.setMaxLines(4);
        value.setMovementMethod(android.text.method.ScrollingMovementMethod.getInstance());
        value.setVerticalScrollBarEnabled(false);
        value.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        LinearLayout.LayoutParams valueParams = Ui.matchWidthWrap();
        valueParams.topMargin = Ui.dp(this, 8);
        section.addView(value, valueParams);
        if (action != null) value.setOnClickListener(view -> action.run());
        value.setOnTouchListener((view, event) -> {
            int actionMasked = event.getActionMasked();
            if (actionMasked == android.view.MotionEvent.ACTION_DOWN
                    && (view.canScrollVertically(-1) || view.canScrollVertically(1))) {
                requestProfileBioDisallowIntercept(view, true);
            } else if (actionMasked == android.view.MotionEvent.ACTION_UP
                    || actionMasked == android.view.MotionEvent.ACTION_CANCEL) {
                requestProfileBioDisallowIntercept(view, false);
            }
            return false;
        });
        return section;
    }

    private void requestProfileBioDisallowIntercept(View view, boolean disallow) {
        android.view.ViewParent parent = view.getParent();
        while (parent != null) {
            parent.requestDisallowInterceptTouchEvent(disallow);
            if (parent instanceof View parentView) parent = parentView.getParent();
            else break;
        }
    }

    private void renderProfileFieldEditor(
            LinearLayout content,
            Models.Profile loaded,
            ProfileDestination destination,
            ProfileSaveControl saveButton,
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
                int selectedOptionColor = getColor(R.color.primary_soft);
                int defaultOptionColor = getColor(R.color.surface);
                int[] optionBackgroundColors = new int[values.length];
                android.animation.ValueAnimator[] optionBackgroundAnimators =
                        new android.animation.ValueAnimator[values.length];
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
                    optionBackgroundColors[index] = isSelected ? selectedOptionColor : defaultOptionColor;
                    option.setBackgroundColor(optionBackgroundColors[index]);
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
                    int optionIndex = 0;
                    for (int index = 0; index < radioGroup.getChildCount(); index++) {
                        View child = radioGroup.getChildAt(index);
                        if (child instanceof RadioButton option) {
                            int animationIndex = optionIndex++;
                            boolean isSelected = option.getId() == checkedId;
                            int targetColor = isSelected ? selectedOptionColor : defaultOptionColor;
                            if (optionBackgroundAnimators[animationIndex] != null) {
                                optionBackgroundAnimators[animationIndex].cancel();
                            }
                            android.animation.ValueAnimator backgroundAnimator =
                                    android.animation.ValueAnimator.ofObject(
                                            new android.animation.ArgbEvaluator(),
                                            optionBackgroundColors[animationIndex], targetColor);
                            backgroundAnimator.setDuration(180);
                            backgroundAnimator.setInterpolator(
                                    new android.view.animation.DecelerateInterpolator());
                            backgroundAnimator.addUpdateListener(animation -> {
                                int color = (int) animation.getAnimatedValue();
                                optionBackgroundColors[animationIndex] = color;
                                option.setBackgroundColor(color);
                            });
                            optionBackgroundAnimators[animationIndex] = backgroundAnimator;
                            backgroundAnimator.start();
                            option.setCompoundDrawablesRelativeWithIntrinsicBounds(
                                    0, 0, isSelected ? R.drawable.ic_check_mark : 0, 0);
                            option.animate().cancel();
                            option.setAlpha(isSelected ? 0.84f : 1f);
                            if (isSelected) {
                                option.animate().alpha(1f).setDuration(180)
                                        .setInterpolator(new android.view.animation.DecelerateInterpolator())
                                        .start();
                            }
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
                TextView characterCount = Ui.muted(this, profileBioCharacterCount(bio.getText()));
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
                        characterCount.setText(profileBioCharacterCount(s));
                    }
                    @Override public void afterTextChanged(Editable editable) { }
                });
                saveAction[0] = () -> saveProfileField(destination, bio.getText().toString(),
                        "Đã cập nhật giới thiệu.", saveButton);
            }
            default -> { }
        }
        saveButton.setReady(saveAction[0] != null);
    }

    private String profileBioCharacterCount(CharSequence text) {
        return text.length() + "/280";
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

    private LinearLayout.LayoutParams profilePasswordInputParams() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 64));
    }

    private FrameLayout createProfilePasswordField(EditText input) {
        input.setPadding(Ui.dp(this, 20), Ui.dp(this, 8), Ui.dp(this, 60), Ui.dp(this, 8));

        FrameLayout container = new FrameLayout(this);
        container.addView(input, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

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
            toggle.setImageResource(showPassword
                    ? R.drawable.ic_visibility_off : R.drawable.ic_visibility);
            toggle.setContentDescription(showPassword ? "Ẩn mật khẩu" : "Hiện mật khẩu");
            toggle.setSelected(showPassword);
            input.requestFocus();
            InputMethodManager inputMethodManager =
                    (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
            if (inputMethodManager != null) {
                inputMethodManager.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT);
            }
        });
        return container;
    }

    private void saveProfileField(
            ProfileDestination destination,
            String value,
            String successMessage,
            ProfileSaveControl saveButton) {
        String accountId = currentAccountId();
        long generation = accountId == null ? -1 : chatRepository.generationForAccount(accountId);
        saveButton.setLoading(true);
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
                saveButton.setLoading(false);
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
        content.addView(listSectionHeading("Phương thức đăng nhập"), Ui.matchWidthWrap());
        LinearLayout loginMethods = Ui.column(this, 0);
        loginMethods.setBackgroundColor(getColor(R.color.surface));
        loginMethods.addView(profileSecurityStatusRow("Email",
                loaded.email),
                Ui.matchWidthWrap());
        addProfileDivider(loginMethods);
        String phoneStatus = loaded.phoneE164.isBlank() ? "Chưa cập nhật" : loaded.phoneE164;
        loginMethods.addView(profileSecurityStatusActionRow("Điện thoại", phoneStatus, () -> {
            phoneUpdateReturnDestination = ProfileDestination.ACCOUNT_SECURITY;
            navigateToProfileDestination(ProfileDestination.UPDATE_PHONE);
        }), Ui.matchWidthWrap());
        content.addView(loginMethods, Ui.matchWidthWrap());

        content.addView(listSectionHeading("Mật khẩu và thiết bị"), Ui.matchWidthWrap());
        LinearLayout securityActions = Ui.column(this, 0);
        securityActions.setBackgroundColor(getColor(R.color.surface));
        View changePasswordRow = profileActionRow(R.drawable.ic_security, "Đổi mật khẩu",
                "", this::beginPasswordChange, 64);
        securityActions.addView(changePasswordRow, Ui.matchWidthWrap());
        addProfileDivider(securityActions);
        View totpRow = createTotpStatusActionRow();
        securityActions.addView(totpRow, Ui.matchWidthWrap());
        addProfileDivider(securityActions);
        View syncRow = profileActionRow(R.drawable.ic_sync, "Chuyển đổi thiết bị", "",
                this::beginDeviceSwitchQrChallenge, 64);
        securityActions.addView(syncRow, Ui.matchWidthWrap());
        addProfileDivider(securityActions);
        securityActions.addView(profileLogoutActionRow(), Ui.matchWidthWrap());
        content.addView(securityActions, Ui.matchWidthWrap());

    }

    private View createTotpStatusActionRow() {
        LinearLayout row = Ui.row(this, 0);
        android.util.TypedValue selectableBackground = new android.util.TypedValue();
        if (getTheme().resolveAttribute(android.R.attr.selectableItemBackground,
                selectableBackground, true)) {
            row.setBackgroundResource(selectableBackground.resourceId);
        }
        row.setPadding(Ui.dp(this, 16), Ui.dp(this, 8), Ui.dp(this, 16), Ui.dp(this, 8));
        row.setMinimumHeight(Ui.dp(this, 64));
        row.setClickable(false);
        row.setFocusable(false);

        ImageView icon = new ImageView(this);
        icon.setImageResource(R.drawable.ic_totp_status);
        icon.setColorFilter(getColor(R.color.primary));
        icon.setContentDescription(null);
        icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        row.addView(icon, new LinearLayout.LayoutParams(Ui.dp(this, 28), Ui.dp(this, 28)));

        LinearLayout labels = Ui.column(this, 4);
        TextView title = Ui.titleSmall(this, "Xác thực 2 bước");
        title.setTextSize(16);
        labels.addView(title, Ui.matchWidthWrap());
        LinearLayout.LayoutParams labelsParams = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        labelsParams.leftMargin = Ui.dp(this, 20);
        row.addView(labels, labelsParams);
        TextView arrow = Ui.muted(this, "›");
        arrow.setTextSize(28);
        arrow.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        row.addView(arrow, Ui.wrap());
        row.setContentDescription("Xác thực 2 bước, đang tải trạng thái");
        loadTotpStatus(row);
        return row;
    }

    private void loadTotpStatus(LinearLayout row) {
        row.setClickable(false);
        row.setFocusable(false);
        row.setOnClickListener(null);
        api.totpEnabled(new ApiClient.Callback<>() {
            @Override
            public void onSuccess(Boolean enabled) {
                if (profileDestination != ProfileDestination.ACCOUNT_SECURITY || isFinishing()) return;
                row.setClickable(true);
                row.setFocusable(true);
                row.setContentDescription("Xác thực 2 bước, "
                        + (Boolean.TRUE.equals(enabled) ? "đã bật" : "chưa bật"));
                row.setOnClickListener(view -> navigateToProfileDestination(Boolean.TRUE.equals(enabled)
                        ? ProfileDestination.TOTP_DISABLE : ProfileDestination.TOTP_SETUP_INTRO));
            }

            @Override
            public void onFailure(ApiClient.ApiFailure failure) {
                if (profileDestination != ProfileDestination.ACCOUNT_SECURITY || isFinishing()) return;
                row.setClickable(true);
                row.setFocusable(true);
                row.setOnClickListener(view -> loadTotpStatus(row));
                row.setContentDescription("Xác thực 2 bước, chạm để tải lại trạng thái");
                showFailureToast(failure);
                handleAuthFailure(failure);
            }
        });
    }

    private void renderTotpSetupIntro(LinearLayout content) {
        content.setGravity(Gravity.CENTER_HORIZONTAL);
        content.setBackgroundColor(getColor(R.color.surface));
        content.setPadding(Ui.dp(this, 20), Ui.dp(this, 20), Ui.dp(this, 20), Ui.dp(this, 20));

        FrameLayout panel = new FrameLayout(this);
        content.addView(panel, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        LinearLayout introduction = Ui.column(this, 0);
        introduction.setGravity(Gravity.CENTER_HORIZONTAL);
        FrameLayout.LayoutParams introductionParams = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        panel.addView(introduction, introductionParams);

        ImageView logo = new ImageView(this);
        logo.setImageResource(R.drawable.ic_totp_setup_logo);
        logo.setScaleType(ImageView.ScaleType.FIT_CENTER);
        logo.setContentDescription("Biểu tượng khóa bảo mật tài khoản");
        introduction.addView(logo,
                new LinearLayout.LayoutParams(Ui.dp(this, 256), Ui.dp(this, 256)));

        TextView description = Ui.body(this,
                "Dùng Google Authenticator hoặc ứng dụng TOTP\ntương ứng để tạo mã OTP.");
        description.setGravity(Gravity.CENTER);
        introduction.addView(description, Ui.marginTop(this, Ui.matchWidthWrap(), 20));

        Button continueButton = Ui.primaryButton(this, "Bước tiếp theo");
        FrameLayout.LayoutParams continueParams = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
        panel.addView(continueButton, continueParams);
        continueButton.setOnClickListener(view -> showTotpReauthenticationDialog());
    }

    private void showTotpReauthenticationDialog() {
        AuthPasswordField passwordField = createAuthPasswordField("Nhập mật khẩu hiện tại");
        EditText currentPassword = passwordField.input;
        currentPassword.setAutofillHints(View.AUTOFILL_HINT_PASSWORD);

        LinearLayout dialogContent = Ui.column(this, 0);
        dialogContent.setPadding(Ui.dp(this, 24), Ui.dp(this, 24),
                Ui.dp(this, 24), Ui.dp(this, 20));
        TextView dialogTitle = Ui.titleSmall(this, "Xác nhận mật khẩu");
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            dialogTitle.setAccessibilityHeading(true);
        }
        dialogContent.addView(dialogTitle, Ui.matchWidthWrap());
        dialogContent.addView(passwordField.container,
                Ui.marginTop(this, Ui.matchWidthWrap(), 16));

        LinearLayout actions = Ui.row(this, 12);
        Button cancelButton = Ui.authSecondaryButton(this, "Huỷ");
        Button continueButton = Ui.authPrimaryButton(this, "Tiếp tục");
        cancelButton.setMinHeight(Ui.dp(this, 56));
        continueButton.setMinHeight(Ui.dp(this, 56));
        continueButton.setTextSize(16);
        LinearLayout.LayoutParams cancelParams = new LinearLayout.LayoutParams(0,
                Ui.dp(this, 56), 1f);
        LinearLayout.LayoutParams continueParams = new LinearLayout.LayoutParams(0,
                Ui.dp(this, 56), 1f);
        continueParams.leftMargin = Ui.dp(this, 12);
        actions.addView(cancelButton, cancelParams);
        actions.addView(continueButton, continueParams);
        dialogContent.addView(actions, Ui.marginTop(this, Ui.matchWidthWrap(), 20));

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setView(dialogContent)
                .create();
        cancelButton.setOnClickListener(view -> dialog.dismiss());
        continueButton.setOnClickListener(view -> {
            String password = currentPassword.getText().toString();
            if (password.isBlank()) {
                showToast("Nhập mật khẩu hiện tại.");
                return;
            }
            setLoading(continueButton, true, "Đang xác minh…");
            cancelButton.setEnabled(false);
            currentPassword.setEnabled(false);
            dialog.setCancelable(false);
            dialog.setCanceledOnTouchOutside(false);
            api.beginTotpSetup(password, new ApiClient.Callback<>() {
                @Override
                public void onSuccess(ApiClient.TotpSetup setup) {
                    if (!dialog.isShowing()
                            || profileDestination != ProfileDestination.TOTP_SETUP_INTRO
                            || isFinishing()) return;
                    dialog.dismiss();
                    setupTotpSecret = setup.secret();
                    setupTotpProvisioningUri = setup.provisioningUri();
                    navigateToProfileDestination(ProfileDestination.TOTP_SETUP_QR);
                }

                @Override
                public void onFailure(ApiClient.ApiFailure failure) {
                    if (!dialog.isShowing()) return;
                    setLoading(continueButton, false, "Tiếp tục");
                    cancelButton.setEnabled(true);
                    currentPassword.setEnabled(true);
                    dialog.setCancelable(true);
                    dialog.setCanceledOnTouchOutside(true);
                    if ("CURRENT_PASSWORD_INCORRECT".equals(failure.code())) {
                        showToast("Mật khẩu hiện tại chưa đúng.");
                    } else {
                        showFailureToast(failure);
                        handleAuthFailure(failure);
                    }
                }
            });
        });
        dialog.setOnShowListener(ignored -> {
            if (dialog.getWindow() != null) {
                dialog.getWindow().setBackgroundDrawableResource(R.drawable.bg_auth_card);
            }
        });
        dialog.show();
    }

    private void renderTotpSetupQr(LinearLayout content) {
        content.setBackgroundColor(getColor(R.color.surface));
        content.setGravity(Gravity.CENTER_HORIZONTAL);
        content.setPadding(Ui.dp(this, 16), Ui.dp(this, 16), Ui.dp(this, 16), Ui.dp(this, 16));
        if (setupTotpSecret == null || setupTotpProvisioningUri == null) {
            content.addView(Ui.body(this, "Mã thiết lập đã hết hạn. Hãy bắt đầu lại."), Ui.matchWidthWrap());
            Button restart = Ui.primaryButton(this, "Thiết lập lại");
            content.addView(restart, Ui.marginTop(this, Ui.matchWidthWrap(), 16));
            restart.setOnClickListener(view -> returnToProfileDestination(ProfileDestination.TOTP_SETUP_INTRO));
            return;
        }
        ImageView qr = new ImageView(this);
        qr.setScaleType(ImageView.ScaleType.FIT_CENTER);
        qr.setContentDescription("Mã QR để thiết lập ứng dụng xác thực");
        try {
            EnumMap<EncodeHintType, Object> hints = new EnumMap<>(EncodeHintType.class);
            hints.put(EncodeHintType.MARGIN, 1);
            hints.put(EncodeHintType.ERROR_CORRECTION, ErrorCorrectionLevel.M);
            BitMatrix matrix = new QRCodeWriter().encode(setupTotpProvisioningUri,
                    BarcodeFormat.QR_CODE, 560, 560, hints);
            Bitmap bitmap = Bitmap.createBitmap(matrix.getWidth(), matrix.getHeight(), Bitmap.Config.ARGB_8888);
            for (int x = 0; x < matrix.getWidth(); x++) {
                for (int y = 0; y < matrix.getHeight(); y++) {
                    bitmap.setPixel(x, y, matrix.get(x, y) ? Color.BLACK : Color.WHITE);
                }
            }
            qr.setImageBitmap(bitmap);
        } catch (WriterException | RuntimeException exception) {
            showToast("Không thể tạo mã QR. Hãy thử lại.");
        }

        RelativeLayout qrStage = new RelativeLayout(this);
        qrStage.setBackgroundColor(getColor(R.color.surface));
        qrStage.setMinimumHeight(Ui.dp(this, 520));

        FrameLayout qrFrame = new FrameLayout(this);
        qrFrame.setId(View.generateViewId());
        qrFrame.setBackgroundResource(R.drawable.bg_auth_setup_surface);
        qrFrame.setPadding(Ui.dp(this, 4), Ui.dp(this, 4), Ui.dp(this, 4), Ui.dp(this, 4));
        qrFrame.addView(qr, new FrameLayout.LayoutParams(
                Ui.dp(this, 256), Ui.dp(this, 256), Gravity.CENTER));
        RelativeLayout.LayoutParams qrFrameParams = new RelativeLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        qrFrameParams.addRule(RelativeLayout.CENTER_IN_PARENT);
        qrStage.addView(qrFrame, qrFrameParams);

        TextView instructions = Ui.body(this, "Quét mã bằng ứng dụng xác thực");
        instructions.setTextSize(20);
        instructions.setGravity(Gravity.CENTER);
        RelativeLayout.LayoutParams instructionsParams = new RelativeLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        instructionsParams.addRule(RelativeLayout.ABOVE, qrFrame.getId());
        instructionsParams.addRule(RelativeLayout.CENTER_HORIZONTAL);
        instructionsParams.leftMargin = Ui.dp(this, 20);
        instructionsParams.rightMargin = Ui.dp(this, 20);
        instructionsParams.bottomMargin = Ui.dp(this, 16);
        qrStage.addView(instructions, instructionsParams);

        TextView manualKeyInstructions = Ui.body(this, "Hoặc nhập khóa thiết lập");
        manualKeyInstructions.setTextColor(getColor(R.color.muted_ink));
        manualKeyInstructions.setTextSize(16);
        manualKeyInstructions.setGravity(Gravity.CENTER);
        manualKeyInstructions.setId(View.generateViewId());
        RelativeLayout.LayoutParams manualKeyInstructionsParams = new RelativeLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        manualKeyInstructionsParams.addRule(RelativeLayout.BELOW, qrFrame.getId());
        manualKeyInstructionsParams.addRule(RelativeLayout.CENTER_HORIZONTAL);
        manualKeyInstructionsParams.topMargin = Ui.dp(this, 16);
        qrStage.addView(manualKeyInstructions, manualKeyInstructionsParams);

        LinearLayout keyPanel = Ui.row(this, 0);
        keyPanel.setGravity(Gravity.CENTER_VERTICAL);
        keyPanel.setBackgroundResource(R.drawable.bg_auth_setup_surface);
        keyPanel.setPadding(Ui.dp(this, 8), Ui.dp(this, 8), Ui.dp(this, 8), Ui.dp(this, 8));
        TextView key = Ui.titleSmall(this, formatTotpSecret(setupTotpSecret));
        key.setTypeface(android.graphics.Typeface.MONOSPACE);
        key.setTextSize(12);
        key.setGravity(Gravity.CENTER);
        key.setContentDescription("Khóa thiết lập TOTP");
        keyPanel.addView(key, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        ImageButton copy = new ImageButton(this);
        copy.setImageResource(R.drawable.ic_copy);
        copy.setColorFilter(getColor(R.color.primary));
        copy.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        copy.setBackgroundResource(R.drawable.bg_auth_copy_button);
        copy.setPadding(0, 0, 0, 0);
        copy.setContentDescription("Sao chép khóa thiết lập");
        LinearLayout.LayoutParams copyParams = new LinearLayout.LayoutParams(
                Ui.dp(this, 48), Ui.dp(this, 48));
        keyPanel.addView(copy, copyParams);
        copy.setOnClickListener(view -> {
            if (copySensitiveText("Khóa thiết lập", setupTotpSecret)) {
                showToast("Đã sao chép khóa thiết lập.");
            }
        });
        RelativeLayout.LayoutParams keyParams = new RelativeLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        keyParams.addRule(RelativeLayout.BELOW, manualKeyInstructions.getId());
        keyParams.addRule(RelativeLayout.CENTER_HORIZONTAL);
        keyParams.topMargin = Ui.dp(this, 16);
        qrStage.addView(keyPanel, keyParams);

        FrameLayout panel = new FrameLayout(this);
        content.addView(panel, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        ScrollView qrScroll = new ScrollView(this);
        hideScrollbars(qrScroll);
        qrScroll.setFillViewport(true);
        FrameLayout.LayoutParams qrContentParams = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        qrContentParams.bottomMargin = Ui.dp(this, 56);
        panel.addView(qrScroll, qrContentParams);
        qrScroll.addView(qrStage, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        Button next = Ui.primaryButton(this, "Tiếp tục");
        FrameLayout.LayoutParams nextParams = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
        panel.addView(next, nextParams);
        next.setOnClickListener(view -> navigateToProfileDestination(ProfileDestination.TOTP_SETUP_OTP));
    }

    private String formatTotpSecret(String secret) {
        StringBuilder formatted = new StringBuilder(secret.length() + secret.length() / 4);
        for (int index = 0; index < secret.length(); index++) {
            if (index > 0 && index % 4 == 0) formatted.append(' ');
            formatted.append(secret.charAt(index));
        }
        return formatted.toString();
    }

    private void renderTotpSetupOtp(LinearLayout content) {
        content.setGravity(Gravity.CENTER_HORIZONTAL);
        content.setPadding(Ui.dp(this, 24), Ui.dp(this, 32), Ui.dp(this, 24), Ui.dp(this, 24));
        if (setupTotpSecret == null) {
            content.addView(Ui.body(this, "Mã thiết lập đã hết hạn. Hãy bắt đầu lại."), Ui.matchWidthWrap());
            return;
        }
        TextView instructions = Ui.body(this, "Nhập mã đang hiển thị trong ứng dụng xác thực.");
        instructions.setGravity(Gravity.CENTER);
        content.addView(instructions, Ui.matchWidthWrap());
        FrameLayout field = new FrameLayout(this);
        EditText code = createEmailOtpCodeInput(field);
        code.setContentDescription("Mã xác thực gồm 6 chữ số");
        content.addView(field, Ui.marginTop(this, Ui.matchWidthWrap(), 24));
        Button confirm = Ui.primaryButton(this, "Xác nhận và bật");
        content.addView(confirm, Ui.marginTop(this, Ui.matchWidthWrap(), 20));
        confirm.setOnClickListener(view -> {
            String value = code.getText().toString().trim();
            if (!value.matches("[0-9]{6}")) {
                showToast("Nhập mã xác thực gồm 6 chữ số.");
                return;
            }
            setLoading(confirm, true, "Đang xác minh…");
            api.confirmTotpSetup(value, new ApiClient.Callback<>() {
                @Override
                public void onSuccess(Void ignored) {
                    if (profileDestination != ProfileDestination.TOTP_SETUP_OTP || isFinishing()) return;
                    setupTotpSecret = null;
                    setupTotpProvisioningUri = null;
                    returnToProfileDestination(ProfileDestination.ACCOUNT_SECURITY);
                    showToast("Xác thực 2 bước đã bật");
                }

                @Override
                public void onFailure(ApiClient.ApiFailure failure) {
                    if (profileDestination != ProfileDestination.TOTP_SETUP_OTP) return;
                    setLoading(confirm, false, "Xác nhận và bật");
                    if ("TOTP_CODE_INVALID".equals(failure.code())) {
                        showToast("Mã chưa đúng hoặc đã hết hạn. Hãy thử mã mới nhất.");
                    } else {
                        showFailureToast(failure);
                        handleAuthFailure(failure);
                    }
                }
            });
        });
    }

    private void renderTotpDisable(LinearLayout content) {
        TextView explanation = Ui.body(this,
                "Nhập mật khẩu và mã xác thực để tắt lớp bảo vệ này.");
        explanation.setPadding(Ui.dp(this, 20), Ui.dp(this, 20), Ui.dp(this, 20), Ui.dp(this, 12));
        content.addView(explanation, Ui.matchWidthWrap());
        EditText password = createFlatProfileInput("Mật khẩu hiện tại",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        EditText code = createFlatProfileInput("Mã 6 số trong ứng dụng", InputType.TYPE_CLASS_NUMBER);
        code.setFilters(new InputFilter[]{new InputFilter.LengthFilter(6)});
        content.addView(password, profileTallInputParams());
        addProfileDivider(content);
        content.addView(code, profileTallInputParams());
        Button disable = Ui.primaryButton(this, "Tắt xác minh 2 bước");
        LinearLayout.LayoutParams disableParams = Ui.matchWidthWrap();
        disableParams.setMargins(Ui.dp(this, 20), Ui.dp(this, 20), Ui.dp(this, 20), 0);
        content.addView(disable, disableParams);
        disable.setOnClickListener(view -> {
            String passwordValue = password.getText().toString();
            String codeValue = code.getText().toString().trim();
            if (passwordValue.isBlank()) {
                showToast("Nhập mật khẩu hiện tại.");
                return;
            }
            if (!codeValue.matches("[0-9]{6}")) {
                showToast("Nhập mã xác thực gồm 6 chữ số.");
                return;
            }
            new AlertDialog.Builder(this)
                    .setTitle("Tắt xác minh 2 bước?")
                    .setMessage("Thiết bị mới sẽ không cần mã từ ứng dụng xác thực.")
                    .setNegativeButton("Hủy", null)
                    .setPositiveButton("Tắt", (dialog, which) -> {
                        setLoading(disable, true, "Đang tắt…");
                        api.disableTotp(passwordValue, codeValue, new ApiClient.Callback<>() {
                            @Override
                            public void onSuccess(Void ignored) {
                                if (profileDestination != ProfileDestination.TOTP_DISABLE) return;
                                returnToProfileDestination(ProfileDestination.ACCOUNT_SECURITY);
                                showToast("Đã tắt xác minh 2 bước.");
                            }

                            @Override
                            public void onFailure(ApiClient.ApiFailure failure) {
                                if (profileDestination != ProfileDestination.TOTP_DISABLE) return;
                                setLoading(disable, false, "Tắt xác minh 2 bước");
                                if ("TOTP_CODE_INVALID".equals(failure.code())) {
                                    showToast("Mã chưa đúng hoặc đã hết hạn. Hãy thử mã mới nhất.");
                                } else if ("TOTP_VERIFICATION_RATE_LIMITED".equals(failure.code())) {
                                    showToast("Bạn đã nhập sai quá nhiều lần. Hãy thử lại sau 15 phút.");
                                } else if ("CURRENT_PASSWORD_INCORRECT".equals(failure.code())) {
                                    showToast("Mật khẩu hiện tại chưa đúng.");
                                } else {
                                    showFailureToast(failure);
                                    handleAuthFailure(failure);
                                }
                            }
                        });
                    }).show();
        });
    }

    private boolean copySensitiveText(String label, String text) {
        ClipboardManager clipboard = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (clipboard == null) {
            showToast("Không thể sao chép lúc này.");
            return false;
        }
        ClipData clip = ClipData.newPlainText(label, text);
        if (Build.VERSION.SDK_INT >= 33) {
            PersistableBundle extras = new PersistableBundle();
            extras.putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true);
            clip.getDescription().setExtras(extras);
        }
        clipboard.setPrimaryClip(clip);
        return true;
    }

    private void beginPasswordChange() {
        String accountId = currentAccountId();
        if (accountId == null || passwordChangeStartInFlight || passwordChangeSubmitInFlight) return;
        String originScreen = currentScreenIdentity;
        passwordChangeStartInFlight = true;
        api.startPasswordChange(new ApiClient.Callback<>() {
            @Override public void onSuccess(ApiClient.PasswordChangeChallenge challenge) {
                passwordChangeStartInFlight = false;
                if (!accountId.equals(currentAccountId()) || !java.util.Objects.equals(originScreen, currentScreenIdentity)) {
                    if (accountId.equals(currentAccountId())) cancelPasswordChangeChallenge(challenge);
                    return;
                }
                clearPasswordChangeChallenge(true);
                passwordChangeChallenge = challenge;
                passwordChangeVerified = false;
                navigateToProfileDestination(ProfileDestination.CHANGE_PASSWORD);
            }

            @Override public void onFailure(ApiClient.ApiFailure failure) {
                passwordChangeStartInFlight = false;
                if (!accountId.equals(currentAccountId()) || !java.util.Objects.equals(originScreen, currentScreenIdentity)) return;
                showFailureToast(failure, "Không thể bắt đầu đổi mật khẩu.");
                handleAuthFailure(failure);
            }
        });
    }

    private void renderChangePasswordPage(LinearLayout content) {
        ApiClient.PasswordChangeChallenge challenge = passwordChangeChallenge;
        if (challenge == null) {
            returnToProfileDestination(ProfileDestination.ACCOUNT_SECURITY);
            return;
        }
        boolean totp = "TOTP".equals(challenge.method());
        content.setGravity(Gravity.CENTER_HORIZONTAL);
        content.setPadding(Ui.dp(this, 24), Ui.dp(this, 32), Ui.dp(this, 24), Ui.dp(this, 24));
        TextView instructions = Ui.body(this, totp
                ? "Nhập mã đang hiển thị trong ứng dụng xác thực."
                : "Nhập mã OTP gửi đến email của bạn.");
        instructions.setGravity(Gravity.CENTER);
        content.addView(instructions, Ui.matchWidthWrap());
        FrameLayout field = new FrameLayout(this);
        EditText code = createEmailOtpCodeInput(field);
        code.setContentDescription(totp ? "Mã xác thực gồm 6 chữ số" : "Mã OTP email gồm 6 chữ số");
        code.setImeOptions(EditorInfo.IME_ACTION_DONE);
        content.addView(field, Ui.marginTop(this, Ui.matchWidthWrap(), 24));
        Button confirm = Ui.primaryButton(this, "Xác nhận");
        content.addView(confirm, Ui.marginTop(this, Ui.matchWidthWrap(), 20));
        code.setOnEditorActionListener((view, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                confirm.performClick();
                return true;
            }
            return false;
        });
        confirm.setOnClickListener(view -> {
            String value = code.getText().toString().trim();
            if (!value.matches("[0-9]{6}")) {
                showToast("Nhập mã xác thực gồm 6 chữ số.");
                return;
            }
            code.setEnabled(false);
            confirm.setEnabled(false);
            api.verifyPasswordChange(challenge.id(), value, new ApiClient.Callback<>() {
                @Override public void onSuccess(Void ignored) {
                    if (passwordChangeChallenge != challenge || profileDestination != ProfileDestination.CHANGE_PASSWORD) return;
                    passwordChangeVerified = true;
                    showAuth(AuthScreen.CHANGE_PASSWORD_NEW, ScreenDirection.FORWARD);
                }

                @Override public void onFailure(ApiClient.ApiFailure failure) {
                    if (passwordChangeChallenge != challenge || profileDestination != ProfileDestination.CHANGE_PASSWORD) return;
                    code.setEnabled(true);
                    confirm.setEnabled(true);
                    if ("PASSWORD_CHANGE_OTP_INVALID".equals(failure.code()) && totp) {
                        clearPasswordChangeChallenge(true);
                        returnToProfileDestination(ProfileDestination.ACCOUNT_SECURITY);
                        showToast("Mã TOTP không đúng!");
                    } else if ("PASSWORD_CHANGE_OTP_INVALID".equals(failure.code())) {
                        showToast("Mã OTP không đúng hoặc đã hết hạn.");
                    } else if ("PASSWORD_CHANGE_OTP_EXPIRED".equals(failure.code())) {
                        clearPasswordChangeChallenge(true);
                        returnToProfileDestination(ProfileDestination.ACCOUNT_SECURITY);
                        showToast("Mã xác thực đã hết hạn. Hãy bắt đầu lại.");
                    } else {
                        showFailureToast(failure, "Không thể xác thực đổi mật khẩu.");
                        handleAuthFailure(failure);
                    }
                }
            });
        });
    }

    private void submitVerifiedPasswordChange(Button confirm, String newPassword) {
        ApiClient.PasswordChangeChallenge challenge = passwordChangeChallenge;
        String accountId = currentAccountId();
        if (challenge == null || !passwordChangeVerified || accountId == null) {
            clearPasswordChangeChallenge(true);
            authScreen = null;
            returnToProfileDestination(ProfileDestination.ACCOUNT_SECURITY);
            showToast("Phiên xác thực đã hết. Hãy bắt đầu lại.");
            return;
        }
        if (passwordChangeSubmitInFlight) return;
        passwordChangeSubmitInFlight = true;
        confirm.setEnabled(false);
        api.changePassword(challenge.id(), newPassword, new ApiClient.Callback<>() {
            @Override public void onSuccess(Session updated) {
                passwordChangeSubmitInFlight = false;
                if (!accountId.equals(currentAccountId())) return;
                try {
                    session = updated;
                    clearPasswordChangeChallenge(false);
                    if (authScreen == AuthScreen.CHANGE_PASSWORD_NEW) {
                        authScreen = null;
                        returnToProfileDestination(ProfileDestination.ACCOUNT_SECURITY);
                    }
                    showToast("Đổi mật khẩu thành công.");
                    connectRealtime();
                    syncCurrentAccount();
                } catch (Exception exception) {
                    clearPasswordChangeChallenge(false);
                    showToast("Đã đổi mật khẩu. Hãy đăng nhập lại.");
                    clearLocalSession();
                }
            }

            @Override public void onFailure(ApiClient.ApiFailure failure) {
                passwordChangeSubmitInFlight = false;
                if (passwordChangeChallenge != challenge || !accountId.equals(currentAccountId())) return;
                confirm.setEnabled(true);
                if ("PASSWORD_CHANGE_SESSION_SAVE_FAILED".equals(failure.code())) {
                    clearPasswordChangeChallenge(false);
                    clearLocalSession();
                    showToast("Đã đổi mật khẩu. Hãy đăng nhập lại.");
                } else if ("PASSWORD_CHANGE_OTP_EXPIRED".equals(failure.code())) {
                    clearPasswordChangeChallenge(true);
                    if (authScreen == AuthScreen.CHANGE_PASSWORD_NEW) {
                        authScreen = null;
                        returnToProfileDestination(ProfileDestination.ACCOUNT_SECURITY);
                    }
                    showToast("Phiên xác thực đã hết. Hãy bắt đầu lại.");
                } else {
                    showFailureToast(failure, "Không thể đổi mật khẩu.");
                    handleAuthFailure(failure);
                }
            }
        });
    }

    private void clearPasswordChangeChallenge(boolean notifyServer) {
        ApiClient.PasswordChangeChallenge challenge = passwordChangeChallenge;
        passwordChangeChallenge = null;
        passwordChangeVerified = false;
        if (notifyServer && challenge != null && session != null) cancelPasswordChangeChallenge(challenge);
    }

    private void cancelPasswordChangeChallenge(ApiClient.PasswordChangeChallenge challenge) {
        api.cancelPasswordChange(challenge.id(), new ApiClient.Callback<>() {
            @Override public void onSuccess(Void ignored) { }
            @Override public void onFailure(ApiClient.ApiFailure failure) { }
        });
    }

    private void renderPhoneUpdatePage(LinearLayout content, Models.Profile loaded,
            ProfileSaveControl saveButton, Runnable[] saveAction) {
        if (!loaded.phoneE164.isBlank()) {
            TextView phoneDescription = Ui.muted(this, "Số điện thoại hiện tại: " + loaded.phoneE164);
            phoneDescription.setPadding(Ui.dp(this, 20), Ui.dp(this, 16), Ui.dp(this, 20), Ui.dp(this, 8));
            content.addView(phoneDescription, Ui.matchWidthWrap());
        }
        EditText phone = createFlatProfileInput("Nhập số điện thoại 10 chữ số", InputType.TYPE_CLASS_NUMBER);
        phone.setFilters(new InputFilter[] {new InputFilter.LengthFilter(10)});
        phone.setText(phoneNumberForEditor(loaded.phoneE164));
        phone.setSelection(phone.length());
        content.addView(phone, profileSingleLineInputParams());
        addProfileDivider(content);
        saveAction[0] = () -> {
            String phoneValue = phone.getText().toString().trim();
            if (!phoneValue.matches("[0-9]{10}")) {
                showToast("Nhập đúng 10 chữ số.");
                return;
            }
            String accountId = currentAccountId();
            long generation = accountId == null ? -1 : chatRepository.generationForAccount(accountId);
            saveButton.setLoading(true);
            api.updatePhone(phoneValue, new ApiClient.Callback<>() {
                @Override
                public void onSuccess(Models.Profile updated) {
                    if (accountId == null || !accountId.equals(currentAccountId())) return;
                    saveProfileSnapshot(accountId, generation, updated);
                    profile = updated;
                    showToast("Cập nhật số điện thoại thành công");
                    if (profileDestination == ProfileDestination.UPDATE_PHONE) {
                        ProfileDestination returnTo = phoneUpdateReturnDestination;
                        phoneUpdateReturnDestination = ProfileDestination.PERSONAL_INFO;
                        returnToProfileDestination(returnTo);
                    }
                }

                @Override
                public void onFailure(ApiClient.ApiFailure failure) {
                    if (profileDestination != ProfileDestination.UPDATE_PHONE) return;
                    saveButton.setLoading(false);
                    showFailureToast(failure);
                    handleAuthFailure(failure);
                }
            });
        };
        saveButton.setReady(true);
    }

    private String phoneNumberForEditor(String phoneE164) {
        if (phoneE164 == null || phoneE164.isBlank()) return "";
        if (phoneE164.startsWith("+84")) return "0" + phoneE164.substring(3);
        if (phoneE164.startsWith("84")) return "0" + phoneE164.substring(2);
        return phoneE164;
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
        pickerRow.setPadding(Ui.dp(this, 20), Ui.dp(this, 20), Ui.dp(this, 20), Ui.dp(this, 20));
        for (int index = 0; index < pickers.length; index++) {
            LinearLayout column = Ui.column(this, 0);
            column.setPadding(Ui.dp(this, 4), 0, Ui.dp(this, 4), 0);
            TextView label = Ui.muted(this, labels[index]);
            label.setTextSize(16);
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

    private void beginDeviceSwitchQrChallenge() {
        String accountId = currentAccountId();
        if (accountId == null || sourceQrStartInFlight) return;
        if (sourceQrWaitingInBackground) clearSourceDeviceSwitchQr();
        String originScreen = currentScreenIdentity;
        ProfileDestination returnDestination = profileDestination == null
                ? ProfileDestination.OVERVIEW : profileDestination;
        sourceQrStartInFlight = true;
        api.startDeviceSwitchQr(new ApiClient.Callback<>() {
            @Override public void onSuccess(ApiClient.DeviceSwitchQrChallenge challenge) {
                sourceQrStartInFlight = false;
                if (!accountId.equals(currentAccountId()) || !java.util.Objects.equals(originScreen, currentScreenIdentity)) {
                    api.cancelDeviceSwitchQr(challenge.id(), new ApiClient.Callback<>() {
                        @Override public void onSuccess(Void ignored) { }
                        @Override public void onFailure(ApiClient.ApiFailure failure) { }
                    });
                    return;
                }
                sourceQrChallenge = challenge;
                sourceQrReturnDestination = returnDestination;
                navigateToProfileDestination(ProfileDestination.DEVICE_SYNC_OTP);
            }

            @Override public void onFailure(ApiClient.ApiFailure failure) {
                sourceQrStartInFlight = false;
                if (!accountId.equals(currentAccountId())) return;
                showFailureToast(failure, "Không thể bắt đầu chuyển thiết bị.");
                handleAuthFailure(failure);
            }
        });
    }

    private void renderDeviceSwitchOtp(LinearLayout content) {
        ApiClient.DeviceSwitchQrChallenge challenge = sourceQrChallenge;
        if (challenge == null) {
            returnToProfileDestination(sourceQrReturnDestination);
            return;
        }
        boolean totp = "TOTP".equals(challenge.method());
        content.setGravity(Gravity.CENTER_HORIZONTAL);
        content.setPadding(Ui.dp(this, 24), Ui.dp(this, 32), Ui.dp(this, 24), Ui.dp(this, 24));
        TextView instructions = Ui.body(this, totp
                ? "Nhập mã đang hiển thị trong ứng dụng xác thực."
                : "Nhập mã OTP đã gửi đến email của bạn.");
        instructions.setGravity(Gravity.CENTER);
        content.addView(instructions, Ui.matchWidthWrap());
        FrameLayout field = new FrameLayout(this);
        EditText code = createEmailOtpCodeInput(field);
        code.setContentDescription(totp ? "Mã xác thực gồm 6 chữ số" : "Mã OTP email gồm 6 chữ số");
        content.addView(field, Ui.marginTop(this, Ui.matchWidthWrap(), 24));
        Button confirm = Ui.primaryButton(this, "Xác nhận");
        content.addView(confirm, Ui.marginTop(this, Ui.matchWidthWrap(), 20));
        confirm.setOnClickListener(view -> {
            String value = code.getText().toString().trim();
            if (!value.matches("[0-9]{6}")) {
                showToast("Nhập mã xác thực gồm 6 chữ số.");
                return;
            }
            setLoading(confirm, true, "Đang xác minh…");
            api.verifyDeviceSwitchQr(challenge.id(), value, new ApiClient.Callback<>() {
                @Override public void onSuccess(Void ignored) {
                    if (sourceQrChallenge != challenge || profileDestination != ProfileDestination.DEVICE_SYNC_OTP) return;
                    showSourceDeviceSwitchLoading(ProfileDestination.DEVICE_SYNC_PREPARING, "Đang chuẩn bị mã QR");
                    prepareSourceDeviceSwitchQr(challenge);
                }

                @Override public void onFailure(ApiClient.ApiFailure failure) {
                    if (sourceQrChallenge != challenge || profileDestination != ProfileDestination.DEVICE_SYNC_OTP) return;
                    setLoading(confirm, false, "Xác nhận");
                    if ("DEVICE_SWITCH_OTP_INVALID".equals(failure.code()) && totp) {
                        returnToProfileDestination(sourceQrReturnDestination);
                        showToast("Mã TOTP không đúng!");
                    } else if ("DEVICE_SWITCH_OTP_INVALID".equals(failure.code())) {
                        showToast("Mã OTP không đúng hoặc đã hết hạn.");
                    } else {
                        showFailureToast(failure, "Không thể xác thực chuyển thiết bị.");
                        handleAuthFailure(failure);
                    }
                }
            });
        });
    }

    private void showSourceDeviceSwitchLoading(ProfileDestination destination, String description) {
        View focused = getCurrentFocus();
        if (focused != null) hideSoftKeyboard(focused);
        if (profileDestination == ProfileDestination.DEVICE_SYNC_QR) discardDeviceSwitchQrBitmap();
        ScreenSwap swap = beginScreenSwap("profile:" + destination.name(), ScreenDirection.FORWARD);
        profileDestination = destination;
        LinearLayout content = Ui.column(this, 0);
        content.setBackgroundColor(getColor(R.color.canvas));
        int inset = Ui.dp(this, KEY_SETUP_LOADING_PADDING_DP);
        content.setPadding(inset, inset, inset, inset);
        sourceQrProgressLabel = showDeviceSwitchLoading(content, description);
        root.addView(content, Ui.match());
        finishScreenSwap(swap);
    }

    private void prepareSourceDeviceSwitchQr(ApiClient.DeviceSwitchQrChallenge challenge) {
        Session source = session;
        DeviceIdentityManager.DeviceIdentity sourceIdentity = identity;
        if (source == null || sourceIdentity == null) {
            returnToProfileDestination(sourceQrReturnDestination);
            showToast("Phiên đăng nhập đã hết. Hãy đăng nhập lại.");
            return;
        }
        ensureAccountEcdhKeyRegistered(source, failure -> {
            if (sourceQrChallenge != challenge || profileDestination != ProfileDestination.DEVICE_SYNC_PREPARING) return;
            if (failure != null) {
                returnToProfileDestination(sourceQrReturnDestination);
                showToast("Không thể chuẩn bị khóa tài khoản.");
                return;
            }
            String token = DeviceSwitchKeyTransfer.newPairingToken();
            api.registerDeviceSwitchQr(challenge.id(), token, new ApiClient.Callback<>() {
                @Override public void onSuccess(Instant expiresAt) {
                    if (sourceQrChallenge != challenge || profileDestination != ProfileDestination.DEVICE_SYNC_PREPARING) return;
                    cryptoIo.execute(() -> {
                        DeviceSwitchKeyTransfer.QrOffer offer = null;
                        try {
                            offer = DeviceSwitchKeyTransfer.createQrOffer(source.userId(), token, expiresAt.toEpochMilli(),
                                    sourceIdentity, identities, accountIdentities);
                            Bitmap qr = createQrBitmap(offer.qrValue, 560);
                            DeviceSwitchKeyTransfer.QrOffer completed = offer;
                            mainHandler.post(() -> {
                                if (sourceQrChallenge != challenge || profileDestination != ProfileDestination.DEVICE_SYNC_PREPARING
                                        || session == null || !source.userId().equals(session.userId())) {
                                    completed.close();
                                    qr.recycle();
                                    return;
                                }
                                sourceQrOffer = completed;
                                showDeviceSwitchQrPage(qr);
                                mainHandler.post(sourceQrPoll);
                            });
                        } catch (Exception exception) {
                            if (offer != null) offer.close();
                            mainHandler.post(() -> {
                                if (sourceQrChallenge == challenge) {
                                    returnToProfileDestination(sourceQrReturnDestination);
                                    showToast("Không thể tạo mã QR an toàn. Hãy thử lại.");
                                }
                            });
                        }
                    });
                }

                @Override public void onFailure(ApiClient.ApiFailure failure) {
                    if (sourceQrChallenge != challenge) return;
                    returnToProfileDestination(sourceQrReturnDestination);
                    showFailureToast(failure, "Không thể tạo mã QR chuyển thiết bị.");
                    handleAuthFailure(failure);
                }
            });
        });
    }

    private void pollSourceDeviceSwitchQr() {
        ApiClient.DeviceSwitchQrChallenge challenge = sourceQrChallenge;
        DeviceSwitchKeyTransfer.QrOffer offer = sourceQrOffer;
        if (challenge == null || offer == null || (!sourceQrWaitingInBackground
                && profileDestination != ProfileDestination.DEVICE_SYNC_QR
                && profileDestination != ProfileDestination.DEVICE_SYNC_PROGRESS)
                || sourceQrPollInFlight || sourceQrTransferInFlight) return;
        if (handleSourceQrFinalizationWait(android.os.SystemClock.elapsedRealtime())) return;
        if (!networkAvailable) {
            mainHandler.postDelayed(sourceQrPoll,
                    sourceQrWaitingInBackground ? DEVICE_SWITCH_BACKGROUND_POLL_MS : 5000);
            return;
        }
        sourceQrPollInFlight = true;
        api.sourceDeviceSwitchQrStatus(challenge.id(), new ApiClient.Callback<>() {
            @Override public void onSuccess(ApiClient.DeviceSwitchQrSourceStatus status) {
                sourceQrPollInFlight = false;
                if (sourceQrChallenge != challenge || sourceQrOffer != offer) return;
                if (status.targetUnavailable()) {
                    if (sourceQrWaitingInBackground) clearSourceDeviceSwitchQr();
                    else returnToProfileDestination(sourceQrReturnDestination);
                    showToast("Thiết bị mới đã hủy chuyển đổi.");
                    return;
                }
                if (sourceQrTransferCompleted) {
                    mainHandler.postDelayed(sourceQrPoll,
                            sourceQrWaitingInBackground ? DEVICE_SWITCH_BACKGROUND_POLL_MS : 2500);
                    return;
                }
                if (status.requestId() == null) {
                    mainHandler.postDelayed(sourceQrPoll, 2500);
                    return;
                }
                api.pendingDeviceSyncRequests(new ApiClient.Callback<>() {
                    @Override public void onSuccess(List<Models.PendingDeviceSync> requests) {
                        if (sourceQrChallenge != challenge || sourceQrOffer != offer) return;
                        Models.PendingDeviceSync target = null;
                        for (Models.PendingDeviceSync item : requests) {
                            if (status.requestId().equals(item.requestId)) { target = item; break; }
                        }
                        if (target == null) {
                            mainHandler.postDelayed(sourceQrPoll, 2500);
                            return;
                        }
                        if (!syncingPendingDevices.add(target.deviceId)) return;
                        sourceQrTransferInFlight = true;
                        sourceQrTargetRequestId = target.requestId;
                        if (profileDestination != ProfileDestination.DEVICE_SYNC_PROGRESS) {
                            showSourceDeviceSwitchLoading(ProfileDestination.DEVICE_SYNC_PROGRESS,
                                    "Đang chuyển khóa thiết bị");
                        }
                        if (status.envelopeReady()) {
                            startWrappingConversationKeysForDevice(target, false);
                        } else {
                            submitSourceQrEnvelope(challenge, offer, target);
                        }
                    }

                    @Override public void onFailure(ApiClient.ApiFailure failure) {
                        if (sourceQrChallenge == challenge) mainHandler.postDelayed(sourceQrPoll, 5000);
                        handleAuthFailure(failure);
                    }
                });
            }

            @Override public void onFailure(ApiClient.ApiFailure failure) {
                sourceQrPollInFlight = false;
                if (sourceQrChallenge != challenge) return;
                if ("DEVICE_SWITCH_QR_EXPIRED".equals(failure.code())) {
                    if (sourceQrWaitingInBackground) clearSourceDeviceSwitchQr();
                    else returnToProfileDestination(sourceQrReturnDestination);
                    showToast("Mã QR đã hết hạn. Hãy bắt đầu lại.");
                } else {
                    handleAuthFailure(failure);
                    mainHandler.postDelayed(sourceQrPoll,
                            sourceQrWaitingInBackground ? DEVICE_SWITCH_BACKGROUND_POLL_MS : 5000);
                }
            }
        });
    }

    private boolean handleSourceQrFinalizationWait(long nowElapsed) {
        if (!sourceQrTransferCompleted) return false;
        long waited = Math.max(0L, nowElapsed - sourceQrFinalizationStartedAt);
        if (!sourceQrWaitingInBackground && waited >= DEVICE_SWITCH_SOURCE_WAIT_LIMIT_MS) {
            sourceQrWaitingInBackground = true;
            sourceQrFinalizationNoticeShown = true;
            returnToProfileDestination(sourceQrReturnDestination);
            showToast("Chưa hoàn tất chuyển đổi. Hãy kiểm tra thiết bị mới.");
            mainHandler.postDelayed(sourceQrPoll, DEVICE_SWITCH_BACKGROUND_POLL_MS);
            return true;
        }
        if (!sourceQrFinalizationNoticeShown && waited >= DEVICE_SWITCH_SOURCE_NOTICE_MS) {
            sourceQrFinalizationNoticeShown = true;
            showToast("Thiết bị mới chưa hoàn tất. Hãy kiểm tra thiết bị mới.");
        }
        return false;
    }

    private void submitSourceQrEnvelope(ApiClient.DeviceSwitchQrChallenge challenge,
            DeviceSwitchKeyTransfer.QrOffer offer, Models.PendingDeviceSync target) {
        Session source = session;
        DeviceIdentityManager.DeviceIdentity sourceIdentity = identity;
        if (source == null || sourceIdentity == null) return;
        cryptoIo.execute(() -> {
            try {
                String envelope = DeviceSwitchKeyTransfer.wrapQrOfferKey(
                        offer, source.userId(), target, sourceIdentity, identities);
                mainHandler.post(() -> {
                    if (sourceQrChallenge != challenge || sourceQrOffer != offer) {
                        syncingPendingDevices.remove(target.deviceId);
                        return;
                    }
                    api.submitDeviceSwitchQrEnvelope(challenge.id(), envelope, new ApiClient.Callback<>() {
                        @Override public void onSuccess(Void ignored) {
                            if (sourceQrChallenge == challenge && sourceQrOffer == offer) {
                                startWrappingConversationKeysForDevice(target, false);
                            }
                        }

                        @Override public void onFailure(ApiClient.ApiFailure failure) {
                            if (sourceQrChallenge == challenge) {
                                failDeviceSync(target, failure, "Không thể chuyển khóa đến thiết bị mới.");
                            } else syncingPendingDevices.remove(target.deviceId);
                        }
                    });
                });
            } catch (Exception exception) {
                mainHandler.post(() -> {
                    if (sourceQrChallenge == challenge) {
                        failDeviceSyncLocally(target, "Không thể chuyển khóa an toàn.");
                    } else syncingPendingDevices.remove(target.deviceId);
                });
            }
        });
    }

    private void clearSourceDeviceSwitchQr() {
        clearSourceDeviceSwitchQr(true);
    }

    private void clearSourceDeviceSwitchQr(boolean cancelPending) {
        mainHandler.removeCallbacks(sourceQrPoll);
        ApiClient.DeviceSwitchQrChallenge challenge = sourceQrChallenge;
        sourceQrChallenge = null;
        DeviceSwitchKeyTransfer.QrOffer offer = sourceQrOffer;
        sourceQrOffer = null;
        if (offer != null) offer.close();
        sourceQrPollInFlight = false;
        sourceQrTransferInFlight = false;
        sourceQrTransferCompleted = false;
        sourceQrFinalizationStartedAt = 0L;
        sourceQrFinalizationNoticeShown = false;
        sourceQrWaitingInBackground = false;
        sourceQrRetryCount = 0;
        sourceQrTargetRequestId = null;
        sourceQrProgressLabel = null;
        if (cancelPending && challenge != null && session != null) api.cancelDeviceSwitchQr(challenge.id(), new ApiClient.Callback<>() {
            @Override public void onSuccess(Void ignored) { }
            @Override public void onFailure(ApiClient.ApiFailure failure) { }
        });
    }

    private void renderPendingDeviceSyncRequests(LinearLayout content) {
        LinearLayout section = Ui.column(this, 0);
        content.addView(section, Ui.matchWidthWrap());
        section.addView(listSectionHeading("Yêu cầu chuyển đổi thiết bị"), Ui.matchWidthWrap());
        api.pendingDeviceSyncRequests(new ApiClient.Callback<>() {
            @Override
            public void onSuccess(List<Models.PendingDeviceSync> requests) {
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
                showFailureToast(failure);
                Button reload = Ui.secondaryButton(MainActivity.this, "Tải lại danh sách");
                section.addView(reload, Ui.matchWidthWrap());
                reload.setOnClickListener(view -> refreshCurrentProfileNetworkPage());
                handleAuthFailure(failure);
            }
        });
    }

    private View emptyDeviceSyncRow() {
        TextView empty = homeListState("Không có yêu cầu chuyển đổi nào.");
        empty.setMinimumHeight(Ui.dp(this, 84));
        return empty;
    }

    private void refreshCurrentProfileNetworkPage() {
        if (!networkAvailable) {
            showToast("Không có kết nối mạng.");
            return;
        }
        if (profileDestination != null) showProfileDestination(profileDestination);
    }

    private View pendingDeviceSyncCard(Models.PendingDeviceSync request) {
        LinearLayout row = Ui.row(this, 0);
        row.setBackgroundColor(getColor(R.color.surface));
        row.setPadding(Ui.dp(this, 16), Ui.dp(this, 8), Ui.dp(this, 16), Ui.dp(this, 8));
        row.setMinimumHeight(Ui.dp(this, 84));
        android.util.TypedValue selectableBackground = new android.util.TypedValue();
        if (getTheme().resolveAttribute(android.R.attr.selectableItemBackground,
                selectableBackground, true)) {
            row.setForeground(getDrawable(selectableBackground.resourceId));
        }
        row.setClickable(true);
        row.setFocusable(true);

        String label = request.label == null || request.label.isBlank() ? "Thiết bị mới" : request.label;
        String location = deviceLocationLabel(request.locationCity, request.locationCountry);
        LinearLayout details = Ui.column(this, 2);
        TextView name = Ui.titleSmall(this, label);
        name.setTextSize(16);
        name.setMaxLines(1);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        TextView locationText = Ui.muted(this, location);
        locationText.setTextSize(12);
        locationText.setMaxLines(1);
        locationText.setEllipsize(android.text.TextUtils.TruncateAt.END);
        details.addView(name, Ui.matchWidthWrap());
        details.addView(locationText, Ui.matchWidthWrap());
        row.addView(details, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        row.setContentDescription(label + ", " + location + ". Mở xác nhận chuyển đổi thiết bị.");
        row.setOnClickListener(view -> {
            selectedPendingDeviceSync = request;
            navigateToProfileDestination(ProfileDestination.DEVICE_SYNC_CONFIRMATION);
        });
        return row;
    }

    private void renderDeviceSyncConfirmation(LinearLayout content) {
        content.setGravity(Gravity.CENTER_HORIZONTAL);

        FrameLayout panel = new FrameLayout(this);
        content.addView(panel, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        android.widget.RelativeLayout deviceContent = new android.widget.RelativeLayout(this);
        panel.addView(deviceContent, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        Models.PendingDeviceSync request = selectedPendingDeviceSync;
        TextView deviceName = Ui.titleSmall(this,
                request == null || request.label == null || request.label.isBlank()
                        ? "Thiết bị mới" : request.label);
        deviceName.setId(View.generateViewId());
        deviceName.setGravity(Gravity.CENTER);
        deviceName.setMaxLines(2);
        deviceName.setEllipsize(android.text.TextUtils.TruncateAt.END);
        android.widget.RelativeLayout.LayoutParams nameParams = new android.widget.RelativeLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        nameParams.addRule(android.widget.RelativeLayout.CENTER_IN_PARENT);
        deviceContent.addView(deviceName, nameParams);

        ImageView confirmationPhone = new ImageView(this);
        confirmationPhone.setImageResource(R.drawable.ic_device_switch_confirm);
        confirmationPhone.setScaleType(ImageView.ScaleType.FIT_CENTER);
        confirmationPhone.setContentDescription("Điện thoại xác nhận thiết bị");
        android.widget.RelativeLayout.LayoutParams phoneParams = new android.widget.RelativeLayout.LayoutParams(
                Ui.dp(this, 256), Ui.dp(this, 256));
        phoneParams.addRule(android.widget.RelativeLayout.CENTER_HORIZONTAL);
        phoneParams.addRule(android.widget.RelativeLayout.ABOVE, deviceName.getId());
        phoneParams.bottomMargin = Ui.dp(this, 8);
        deviceContent.addView(confirmationPhone, phoneParams);

        LinearLayout deviceDetails = Ui.column(this, 0);
        deviceDetails.setId(View.generateViewId());
        android.widget.RelativeLayout.LayoutParams detailsParams = new android.widget.RelativeLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        detailsParams.addRule(android.widget.RelativeLayout.BELOW, deviceName.getId());
        detailsParams.topMargin = Ui.dp(this, 32);
        deviceContent.addView(deviceDetails, detailsParams);

        if (request != null) {
            addPendingDeviceDetailRow(deviceDetails, "Yêu cầu lúc", formatDeviceTime(request.requestedAt));
            addProfileDivider(deviceDetails);
            addPendingDeviceDetailRow(deviceDetails, "Hoạt động gần nhất", formatDeviceTime(request.lastActiveAt));
            addProfileDivider(deviceDetails);
            addPendingDeviceDetailRow(deviceDetails, "Vị trí",
                    deviceLocationLabel(request.locationCity, request.locationCountry));
            addProfileDivider(deviceDetails);
            addPendingDeviceDetailRow(deviceDetails, "Fingerprint", request.fingerprint);
        }

        LinearLayout actions = Ui.column(this, 0);
        FrameLayout.LayoutParams actionsParams = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
        panel.addView(actions, actionsParams);

        Button approve = Ui.primaryButton(this, "Đúng, là thiết bị của tôi");
        approve.setTextColor(getColor(R.color.on_primary));
        approve.setBackgroundResource(R.drawable.bg_device_sync_approve);
        approve.setMinHeight(Ui.dp(this, 44));
        actions.addView(approve, Ui.matchWidthWrap());

        Button reject = Ui.primaryButton(this, "Không, huỷ yêu cầu");
        reject.setTextColor(getColor(R.color.on_primary));
        reject.setBackgroundResource(R.drawable.bg_device_sync_reject);
        reject.setMinHeight(Ui.dp(this, 44));
        actions.addView(reject, Ui.marginTop(this, Ui.matchWidthWrap(), 8));

        if (request == null) {
            approve.setEnabled(false);
            reject.setEnabled(false);
            return;
        }

        approve.setOnClickListener(view -> approveDeviceSync(request, true));
        reject.setOnClickListener(view -> {
            approve.setEnabled(false);
            reject.setEnabled(false);
            api.rejectDeviceSync(request.deviceId, new ApiClient.Callback<>() {
                @Override public void onSuccess(Void ignored) {
                    showToast("Đã từ chối yêu cầu chuyển đổi.");
                    if (profileDestination == ProfileDestination.DEVICE_SYNC_CONFIRMATION) {
                        selectedPendingDeviceSync = null;
                        navigateBackFromProfileDestination();
                    }
                }

                @Override public void onFailure(ApiClient.ApiFailure failure) {
                    if (profileDestination == ProfileDestination.DEVICE_SYNC_CONFIRMATION) {
                        approve.setEnabled(true);
                        reject.setEnabled(true);
                    }
                    showFailureToast(failure, "Không thể từ chối yêu cầu chuyển đổi.");
                    handleAuthFailure(failure);
                }
            });
        });
    }

    private void addPendingDeviceDetailRow(LinearLayout container, String label, String value) {
        LinearLayout row = Ui.row(this, 8);
        row.setPadding(0, Ui.dp(this, 8), 0, Ui.dp(this, 8));
        TextView labelView = Ui.muted(this, label);
        labelView.setTextSize(16);
        row.addView(labelView, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.9f));
        TextView valueView = Ui.body(this, value == null || value.isBlank() ? "không rõ" : value);
        valueView.setTextSize(16);
        valueView.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        valueView.setMaxLines(2);
        valueView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        row.addView(valueView, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.1f));
        container.addView(row, Ui.matchWidthWrap());
    }

    private void approveDeviceSync(Models.PendingDeviceSync request, boolean refreshProfile) {
        if (!syncingPendingDevices.add(request.deviceId)) return;
        showDeviceSwitchPasswordDialog(request, refreshProfile);
    }

    private void showDeviceSwitchPasswordDialog(Models.PendingDeviceSync request, boolean refreshProfile) {
        AuthPasswordField passwordField = createAuthPasswordField("Nhập mật khẩu hiện tại");
        EditText currentPassword = passwordField.input;
        currentPassword.setAutofillHints(View.AUTOFILL_HINT_PASSWORD);
        LinearLayout dialogContent = Ui.column(this, 0);
        dialogContent.setPadding(Ui.dp(this, 24), Ui.dp(this, 24),
                Ui.dp(this, 24), Ui.dp(this, 20));
        TextView dialogTitle = Ui.titleSmall(this, "Xác nhận mật khẩu");
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            dialogTitle.setAccessibilityHeading(true);
        }
        dialogContent.addView(dialogTitle, Ui.matchWidthWrap());
        dialogContent.addView(passwordField.container, Ui.marginTop(this, Ui.matchWidthWrap(), 16));
        LinearLayout actions = Ui.row(this, 12);
        Button cancel = Ui.authSecondaryButton(this, "Huỷ");
        Button confirm = Ui.authPrimaryButton(this, "Tiếp tục");
        cancel.setMinHeight(Ui.dp(this, 56));
        confirm.setMinHeight(Ui.dp(this, 56));
        confirm.setTextSize(16);
        LinearLayout.LayoutParams cancelParams = new LinearLayout.LayoutParams(0, Ui.dp(this, 56), 1f);
        LinearLayout.LayoutParams confirmParams = new LinearLayout.LayoutParams(0, Ui.dp(this, 56), 1f);
        confirmParams.leftMargin = Ui.dp(this, 12);
        actions.addView(cancel, cancelParams);
        actions.addView(confirm, confirmParams);
        dialogContent.addView(actions, Ui.marginTop(this, Ui.matchWidthWrap(), 20));
        AlertDialog dialog = new AlertDialog.Builder(this).setView(dialogContent).create();
        cancel.setOnClickListener(view -> {
            syncingPendingDevices.remove(request.deviceId);
            dialog.dismiss();
        });
        confirm.setOnClickListener(view -> {
            String password = currentPassword.getText().toString();
            if (password.isBlank()) {
                showToast("Nhập mật khẩu hiện tại.");
                return;
            }
            setLoading(confirm, true, "Đang xác minh…");
            cancel.setEnabled(false);
            currentPassword.setEnabled(false);
            dialog.setCancelable(false);
            dialog.setCanceledOnTouchOutside(false);
            api.reauthenticateDeviceSwitch(request.deviceId, password, new ApiClient.Callback<>() {
                @Override public void onSuccess(UUID requestId) {
                    if (!dialog.isShowing() || session == null) return;
                    if (!request.requestId.equals(requestId)) {
                        syncingPendingDevices.remove(request.deviceId);
                        dialog.dismiss();
                        showToast("Yêu cầu chuyển đổi đã thay đổi. Hãy tải lại danh sách thiết bị.");
                        return;
                    }
                    dialog.dismiss();
                    createAndShowDeviceSwitchQr(request, refreshProfile);
                }

                @Override public void onFailure(ApiClient.ApiFailure failure) {
                    if (!dialog.isShowing()) return;
                    setLoading(confirm, false, "Tiếp tục");
                    cancel.setEnabled(true);
                    currentPassword.setEnabled(true);
                    dialog.setCancelable(true);
                    dialog.setCanceledOnTouchOutside(true);
                    if ("CURRENT_PASSWORD_INCORRECT".equals(failure.code())) {
                        showToast("Mật khẩu hiện tại chưa đúng.");
                    } else if ("DEVICE_SWITCH_PASSWORD_RATE_LIMITED".equals(failure.code())) {
                        showToast("Bạn đã thử quá nhiều lần. Hãy thử lại sau 15 phút.");
                    } else {
                        showFailureToast(failure, "Không thể xác nhận mật khẩu.");
                        handleAuthFailure(failure);
                    }
                }
            });
        });
        dialog.setOnCancelListener(ignored -> syncingPendingDevices.remove(request.deviceId));
        dialog.setOnShowListener(ignored -> {
            if (dialog.getWindow() != null) {
                dialog.getWindow().setBackgroundDrawableResource(R.drawable.bg_auth_card);
            }
        });
        dialog.show();
    }

    private void createAndShowDeviceSwitchQr(Models.PendingDeviceSync request, boolean refreshProfile) {
        if (session == null || identity == null) {
            syncingPendingDevices.remove(request.deviceId);
            showToast("Phiên đăng nhập đã hết. Hãy đăng nhập lại.");
            return;
        }
        showToast("Đang tạo mã QR bảo vệ khóa tài khoản.");
        Session sourceSession = session;
        UUID userId = sourceSession.userId();
        ensureAccountEcdhKeyRegistered(sourceSession, registrationFailure -> {
            if (session == null || !session.userId().equals(userId)) return;
            if (registrationFailure != null) {
                syncingPendingDevices.remove(request.deviceId);
                showToast("Không thể chuẩn bị khóa tài khoản cho chuyển đổi.");
                return;
            }
            createDeviceSwitchQrAfterRegistration(request, refreshProfile, userId);
        });
    }

    private void createDeviceSwitchQrAfterRegistration(
            Models.PendingDeviceSync request, boolean refreshProfile, UUID userId) {
        cryptoIo.execute(() -> {
            try {
                String payload = DeviceSwitchKeyTransfer.createCapsule(
                        userId, request, identity, identities, accountIdentities);
                Bitmap qr = createQrBitmap(payload, 560);
                mainHandler.post(() -> {
                    if (session == null || !session.userId().equals(userId) || isFinishing()) {
                        qr.recycle();
                        syncingPendingDevices.remove(request.deviceId);
                        return;
                    }
                    showDeviceSwitchQrPage(qr);
                    startWrappingConversationKeysForDevice(request, refreshProfile);
                });
            } catch (Exception exception) {
                mainHandler.post(() -> {
                    syncingPendingDevices.remove(request.deviceId);
                    showToast("Không thể tạo mã QR an toàn. Hãy thử lại.");
                });
            }
        });
    }

    private void showDeviceSwitchQrPage(Bitmap qrBitmap) {
        if (deviceSwitchQrBitmap != null && deviceSwitchQrBitmap != qrBitmap) {
            Bitmap previous = deviceSwitchQrBitmap;
            mainHandler.postDelayed(() -> {
                if (!previous.isRecycled()) previous.recycle();
            }, SCREEN_TRANSITION_DURATION_MS + 50L);
        }
        deviceSwitchQrBitmap = qrBitmap;
        navigateToProfileDestination(ProfileDestination.DEVICE_SYNC_QR);
    }

    private void renderDeviceSwitchQr(LinearLayout content) {
        content.setGravity(Gravity.CENTER_HORIZONTAL);
        RelativeLayout qrStage = new RelativeLayout(this);
        qrStage.setBackgroundColor(getColor(R.color.surface));
        qrStage.setMinimumHeight(Ui.dp(this, 520));
        content.addView(qrStage, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        Bitmap qrBitmap = deviceSwitchQrBitmap;
        if (qrBitmap == null || qrBitmap.isRecycled()) {
            TextView unavailable = Ui.body(this, "Mã QR không còn khả dụng. Hãy bắt đầu lại yêu cầu chuyển đổi.");
            unavailable.setGravity(Gravity.CENTER);
            RelativeLayout.LayoutParams unavailableParams = new RelativeLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            unavailableParams.addRule(RelativeLayout.CENTER_IN_PARENT);
            unavailableParams.leftMargin = Ui.dp(this, 20);
            unavailableParams.rightMargin = Ui.dp(this, 20);
            qrStage.addView(unavailable, unavailableParams);
            return;
        }

        ImageView qrImage = new ImageView(this);
        qrImage.setImageBitmap(qrBitmap);
        qrImage.setScaleType(ImageView.ScaleType.FIT_CENTER);
        qrImage.setContentDescription("Mã QR mã hóa khóa tài khoản cho thiết bị mới");
        FrameLayout qrFrame = new FrameLayout(this);
        qrFrame.setId(View.generateViewId());
        qrFrame.setBackgroundResource(R.drawable.bg_auth_setup_surface);
        qrFrame.setPadding(Ui.dp(this, 4), Ui.dp(this, 4), Ui.dp(this, 4), Ui.dp(this, 4));
        qrFrame.addView(qrImage, new FrameLayout.LayoutParams(Ui.dp(this, 256), Ui.dp(this, 256), Gravity.CENTER));
        RelativeLayout.LayoutParams qrParams = new RelativeLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        qrParams.addRule(RelativeLayout.CENTER_IN_PARENT);
        qrStage.addView(qrFrame, qrParams);

        TextView instructions = Ui.body(this, "Quét mã QR trên thiết bị mới");
        instructions.setTextSize(20);
        instructions.setGravity(Gravity.CENTER);
        RelativeLayout.LayoutParams instructionsParams = new RelativeLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        instructionsParams.addRule(RelativeLayout.ABOVE, qrFrame.getId());
        instructionsParams.addRule(RelativeLayout.CENTER_HORIZONTAL);
        instructionsParams.leftMargin = Ui.dp(this, 20);
        instructionsParams.rightMargin = Ui.dp(this, 20);
        instructionsParams.bottomMargin = Ui.dp(this, 16);
        qrStage.addView(instructions, instructionsParams);
    }

    private void discardDeviceSwitchQrBitmap() {
        Bitmap previous = deviceSwitchQrBitmap;
        deviceSwitchQrBitmap = null;
        if (previous == null) return;
        mainHandler.postDelayed(() -> {
            if (!previous.isRecycled()) previous.recycle();
        }, SCREEN_TRANSITION_DURATION_MS + 50L);
    }

    private Bitmap createQrBitmap(String value, int size) throws WriterException {
        EnumMap<EncodeHintType, Object> hints = new EnumMap<>(EncodeHintType.class);
        hints.put(EncodeHintType.MARGIN, 1);
        hints.put(EncodeHintType.ERROR_CORRECTION, ErrorCorrectionLevel.M);
        BitMatrix matrix = new QRCodeWriter().encode(value, BarcodeFormat.QR_CODE, size, size, hints);
        Bitmap bitmap = Bitmap.createBitmap(matrix.getWidth(), matrix.getHeight(), Bitmap.Config.ARGB_8888);
        for (int x = 0; x < matrix.getWidth(); x++) {
            for (int y = 0; y < matrix.getHeight(); y++) {
                bitmap.setPixel(x, y, matrix.get(x, y) ? Color.BLACK : Color.WHITE);
            }
        }
        return bitmap;
    }

    private void startWrappingConversationKeysForDevice(Models.PendingDeviceSync request, boolean refreshProfile) {
        api.groupKeysForDeviceSync(new ApiClient.Callback<>() {
            @Override
            public void onSuccess(List<Models.GroupKeyForSync> groupKeys) {
                List<Models.GroupKeyTransfer> wrapped = new ArrayList<>();
                wrapNextConversationKeyForDevice(request, groupKeys, 0, wrapped, refreshProfile);
            }

            @Override
            public void onFailure(ApiClient.ApiFailure failure) {
                failDeviceSync(request, failure, "Không lấy được khóa để đồng bộ thiết bị.");
            }
        });
    }

    private void wrapNextConversationKeyForDevice(Models.PendingDeviceSync request,
            List<Models.GroupKeyForSync> groupKeys, int index,
            List<Models.GroupKeyTransfer> wrapped, boolean refreshProfile) {
        if (index >= groupKeys.size()) {
            api.approveDeviceSync(request.deviceId, wrapped, new ApiClient.Callback<>() {
                @Override
                public void onSuccess(Void ignored) {
                    finishWrappingGroupKeys(request, refreshProfile);
                }

                @Override
                public void onFailure(ApiClient.ApiFailure failure) {
                    failDeviceSync(request, failure, "Không lưu được khóa cho thiết bị mới.");
                }
            });
            return;
        }
        Models.GroupKeyForSync groupKey = groupKeys.get(index);
        conversationKeys.keyForId(groupKey.conversationId, groupKey.keyId, identity,
                new ApiClient.Callback<>() {
                    @Override
                    public void onSuccess(byte[] rootKey) {
                        cryptoIo.execute(() -> {
                            try {
                                List<MessageCrypto.KeyEnvelope> envelopes = MessageCrypto.wrapGroupKey(
                                        rootKey, identities, identity, groupKey.conversationId, groupKey.keyId,
                                        List.of(request.toRecipientDevice()));
                                Models.GroupKeyTransfer transfer = new Models.GroupKeyTransfer(
                                        groupKey.conversationId, groupKey.keyId, envelopes.get(0));
                                java.util.Arrays.fill(rootKey, (byte) 0);
                                wrapped.add(transfer);
                                mainHandler.post(() -> wrapNextConversationKeyForDevice(
                                        request, groupKeys, index + 1, wrapped, refreshProfile));
                            } catch (Exception exception) {
                                java.util.Arrays.fill(rootKey, (byte) 0);
                                mainHandler.post(() -> {
                                    failDeviceSyncLocally(request, "Không thể chuyển khóa an toàn cho thiết bị mới.");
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

    private void finishWrappingGroupKeys(Models.PendingDeviceSync request, boolean refreshProfile) {
        api.completeDeviceSync(request.deviceId, new ApiClient.Callback<>() {
            @Override
            public void onSuccess(Void ignored) {
                syncingPendingDevices.remove(request.deviceId);
                if (request.requestId.equals(sourceQrTargetRequestId)) {
                    sourceQrTransferInFlight = false;
                    sourceQrTransferCompleted = true;
                    sourceQrFinalizationStartedAt = android.os.SystemClock.elapsedRealtime();
                    sourceQrFinalizationNoticeShown = false;
                    if (sourceQrProgressLabel != null) {
                        sourceQrProgressLabel.setText("Đang hoàn tất chuyển đổi thiết bị");
                    }
                    mainHandler.postDelayed(sourceQrPoll, 2500);
                } else {
                    showToast("Đang chờ thiết bị mới tải khóa và lịch sử.");
                }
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

    }

    private void failDeviceSync(Models.PendingDeviceSync request, ApiClient.ApiFailure failure, String fallback) {
        syncingPendingDevices.remove(request.deviceId);
        boolean sourceQr = request.requestId.equals(sourceQrTargetRequestId) && sourceQrChallenge != null;
        if (sourceQr) sourceQrTransferInFlight = false;
        boolean canRetry = sourceQr && !failure.requiresSignIn() &&
                (failure.httpStatus() == 0 || failure.httpStatus() == 408 || failure.httpStatus() >= 500);
        if (canRetry && sourceQrRetryCount++ < 3) {
            if (sourceQrRetryCount == 1) showToast("Kết nối gián đoạn. Đang thử lại.");
            mainHandler.postDelayed(sourceQrPoll, 5000);
            return;
        }
        if (sourceQr && !failure.requiresSignIn()) returnToProfileDestination(sourceQrReturnDestination);
        if ("DEVICE_SYNC_SOURCE_KEYS_INCOMPLETE".equals(failure.code())) {
            showToast("Máy này thiếu khóa lịch sử. Hãy dùng máy đang giữ các khóa còn thiếu.");
        } else {
            showFailureToast(failure, fallback);
        }
        handleAuthFailure(failure);
    }

    private void failDeviceSyncLocally(Models.PendingDeviceSync request, String message) {
        syncingPendingDevices.remove(request.deviceId);
        if (request.requestId.equals(sourceQrTargetRequestId) && sourceQrChallenge != null) {
            sourceQrTransferInFlight = false;
            returnToProfileDestination(sourceQrReturnDestination);
        }
        showToast(message);
    }

    private void renderDeviceSessions(LinearLayout content, boolean showHeading) {
        LinearLayout section = Ui.column(this, 0);
        content.addView(section, showHeading
                ? Ui.marginTop(this, Ui.matchWidthWrap(), 20) : Ui.matchWidthWrap());
        if (showHeading) {
            section.addView(listSectionHeading("Thiết bị đang đăng nhập"), Ui.matchWidthWrap());
        }
        api.activeDevices(new ApiClient.Callback<>() {
            @Override
            public void onSuccess(List<Models.ActiveDevice> devices) {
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
                showFailureToast(failure);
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
        row.setContentDescription(label + ", " + deviceLocationLabel(device));
        row.setOnClickListener(view -> showDeviceDetails(device));
        return row;
    }

    private String deviceLocationLabel(Models.ActiveDevice device) {
        return deviceLocationLabel(device.city, device.country);
    }

    private String deviceLocationLabel(String rawCity, String rawCountry) {
        String city = rawCity == null ? "" : rawCity.trim();
        String country = rawCountry == null ? "" : rawCountry.trim();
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
        title.setMaxLines(1);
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
        valueView.setMaxLines(1);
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
        boolean draftConversation = isPendingDirectConversation(conversation.id);
        groupMembersReturnConversation = null;
        if (!draftConversation && pendingDirectConversationId != null) {
            pendingDirectConversationId = null;
            pendingDirectFriend = null;
            pendingDirectCreationInProgress = false;
        }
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
        conversationReadinessErrorNotified = false;
        conversationHistoryHasMore = true;
        conversationOlderAttemptedBefore = 0;
        pendingConversationHighlightSequence = 0;
        lastMessageSequence = 0;
        lastRenderedFirstSequence = 0;
        lastRenderedLastSequence = 0;
        lastRenderedPendingCount = 0;
        conversationInitialScrollPending = true;
        conversationSearchGeneration++;
        conversationSearchActive = false;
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
        conversationSearchField.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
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
        if (draftConversation) conversationSearchButton.setVisibility(View.GONE);
        header.addView(conversationSearchButton, new LinearLayout.LayoutParams(Ui.dp(this, 44), Ui.dp(this, 48)));
        conversationCallActions = null;
        if ("DIRECT".equals(conversation.type)) {
            LinearLayout callActions = Ui.row(this, 0);
            callActions.addView(directCallButton(R.drawable.ic_call_voice, "Gọi thoại", Models.CallMedia.AUDIO),
                    new LinearLayout.LayoutParams(Ui.dp(this, 44), Ui.dp(this, 48)));
            callActions.addView(directCallButton(R.drawable.ic_call_video, "Gọi video", Models.CallMedia.VIDEO),
                    new LinearLayout.LayoutParams(Ui.dp(this, 44), Ui.dp(this, 48)));
            conversationCallActions = callActions;
            header.addView(callActions, Ui.wrap());
        }
        if ("GROUP".equals(conversation.type) && !draftConversation) {
            ImageButton groupMenuButton = new ImageButton(this);
            groupMenuButton.setImageResource(R.drawable.ic_more_vertical);
            groupMenuButton.setColorFilter(Color.WHITE);
            groupMenuButton.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            groupMenuButton.setBackgroundColor(Color.TRANSPARENT);
            groupMenuButton.setContentDescription("Tuỳ chọn nhóm");
            groupMenuButton.setOnClickListener(view -> showGroupManagement(selectedConversation));
            header.addView(groupMenuButton, new LinearLayout.LayoutParams(Ui.dp(this, 44), Ui.dp(this, 48)));
        }
        shell.addView(header, Ui.matchWidthWrap());

        chatStatus = Ui.status(this, "");
        chatStatus.setVisibility(View.GONE);
        chatStatus.setPadding(Ui.dp(this, 16), 0, Ui.dp(this, 16), Ui.dp(this, 4));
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
            private int scrollState;

            @Override public void onScrollStateChanged(android.widget.AbsListView view, int state) {
                scrollState = state;
                if (state == SCROLL_STATE_IDLE) markVisibleConversationRead();
            }

            @Override public void onScroll(android.widget.AbsListView view, int firstVisibleItem,
                    int visibleItemCount, int totalItemCount) {
                if (scrollState != SCROLL_STATE_IDLE && firstVisibleItem < previousFirstVisible && firstVisibleItem <= 2
                        && !conversationOlderPageLoading && conversationHistoryHasMore
                        && selectedConversation != null && !conversationSearchActive) {
                    loadOlderConversationMessages(selectedConversation);
                }
                previousFirstVisible = firstVisibleItem;
                if (scrollState == SCROLL_STATE_IDLE) markVisibleConversationRead();
            }
        });

        conversationSearchResults = new ListView(this);
        hideScrollbars(conversationSearchResults);
        conversationSearchResults.setDivider(null);
        conversationSearchResults.setSelector(android.R.color.transparent);
        conversationSearchResults.setClipToPadding(false);
        conversationSearchResults.setPadding(Ui.dp(this, 12), Ui.dp(this, 12),
                Ui.dp(this, 12), Ui.dp(this, 12));
        conversationSearchResults.setVisibility(View.GONE);
        conversationSearchAdapter = new android.widget.BaseAdapter() {
            @Override public int getCount() { return conversationSearchMessages.size(); }
            @Override public ConversationHistorySearch.Match getItem(int position) {
                return conversationSearchMessages.get(position);
            }
            @Override public long getItemId(int position) {
                return getItem(position).message.sequenceNumber;
            }
            @Override public View getView(int position, View convertView, ViewGroup parent) {
                ConversationHistorySearch.Match match = getItem(position);
                DecryptedMessage message = new DecryptedMessage(match.message, match.plaintext);
                LinearLayout item = Ui.column(MainActivity.this, 0);
                item.addView(conversationSearchResultRow(match,
                        messageSenderName(message, selectedConversation), displayMessageText(message)),
                        Ui.matchWidthWrap());
                View divider = new View(MainActivity.this);
                divider.setBackgroundColor(getColor(R.color.chat_divider));
                LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(MainActivity.this, 1));
                params.leftMargin = Ui.dp(MainActivity.this, 72);
                item.addView(divider, params);
                return item;
            }
        };
        conversationSearchResults.setAdapter(conversationSearchAdapter);
        FrameLayout historyContainer = new FrameLayout(this);
        historyContainer.addView(conversationTimelineView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        historyContainer.addView(conversationSearchResults, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        shell.addView(historyContainer,
                new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        LinearLayout composer = Ui.row(this, 4);
        composer.setBackgroundColor(getColor(R.color.surface));
        composer.setPadding(Ui.dp(this, 8), Ui.dp(this, 8), Ui.dp(this, 8), Ui.dp(this, 8));
        ImageButton emoji = composerIconButton(R.drawable.ic_composer_emoji, "Chèn emoji");
        ImageButton attach = composerIconButton(R.drawable.ic_attach, "Đính kèm tệp, ảnh hoặc chụp ảnh");
        ImageButton image = composerIconButton(R.drawable.ic_composer_image, "Chọn ảnh hoặc video từ thiết bị");
        conversationAttachButton = attach;
        conversationImageButton = image;
        EditText text = Ui.input(this, "Nhập tin nhắn...",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        text.setBackgroundColor(Color.TRANSPARENT);
        text.setPadding(Ui.dp(this, 12), Ui.dp(this, 8), Ui.dp(this, 12), Ui.dp(this, 8));
        text.setMaxLines(4);
        text.setMinHeight(Ui.dp(this, 44));
        text.setImeOptions(EditorInfo.IME_ACTION_SEND | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        text.setContentDescription("Nhập tin nhắn đã mã hóa");
        conversationMessageInput = text;
        ImageButton send = composerIconButton(R.drawable.ic_send, "Gửi tin nhắn");
        conversationSendButton = send;
        boolean composerEnabled = draftConversation || !networkAvailable;
        send.setEnabled(composerEnabled);
        attach.setEnabled(composerEnabled);
        image.setEnabled(composerEnabled);
        composer.addView(emoji, new LinearLayout.LayoutParams(Ui.dp(this, 44), Ui.dp(this, 44)));
        composer.addView(text, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        composer.addView(attach, new LinearLayout.LayoutParams(Ui.dp(this, 44), Ui.dp(this, 44)));
        composer.addView(image, new LinearLayout.LayoutParams(Ui.dp(this, 44), Ui.dp(this, 44)));
        composer.addView(send, new LinearLayout.LayoutParams(Ui.dp(this, 44), Ui.dp(this, 44)));
        bindComposerActions(text, attach, image, send);
        EmojiPickerView emojiPicker = new EmojiPickerView(this, text, emoji);
        conversationEmojiPicker = emojiPicker;
        text.setOnClickListener(view -> {
            if (emojiPicker.close()) Ui.requestSoftKeyboard(this, text);
        });
        LinearLayout composeArea = Ui.column(this, 0);
        composeArea.setBackgroundColor(getColor(R.color.surface));
        replyPreview = Ui.row(this, 8);
        replyPreview.setGravity(Gravity.CENTER_VERTICAL);
        replyPreview.setPadding(Ui.dp(this, 12), Ui.dp(this, 8), Ui.dp(this, 8), 0);
        replyPreview.setVisibility(View.GONE);
        composeArea.addView(replyPreview, Ui.matchWidthWrap());
        composeArea.addView(composer, Ui.matchWidthWrap());
        int emojiHeight = Math.min(Ui.dp(this, 248), getResources().getDisplayMetrics().heightPixels / 3);
        composeArea.addView(emojiPicker, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, emojiHeight));
        conversationComposer = composeArea;
        if (isClosedGroup(conversation)) composeArea.setVisibility(View.GONE);
        shell.addView(composeArea, Ui.matchWidthWrap());
        root.addView(shell, Ui.match());
        finishScreenSwap(swap);
        if (!draftConversation) {
            observeConversationMessages(conversation);
            observeConversationOutbox(conversation);
            loadMessages(conversation, false);
        }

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
                return true;
            }
            return false;
        });
        send.setOnClickListener(view -> {
            Models.Conversation active = selectedConversation;
            if (active != null) sendTextMessage(active, text, send);
        });
        text.setOnEditorActionListener((view, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                Models.Conversation active = selectedConversation;
                if (active != null) sendTextMessage(active, text, send);
                return true;
            }
            return false;
        });
        attach.setOnClickListener(view -> showChatAttachmentChoices());
        image.setOnClickListener(view -> openChatGallery());
        if (!draftConversation) setChatStatus("Hiển thị tin nhắn đã lưu trên thiết bị…");
        if (!draftConversation && "GROUP".equals(conversation.type)) {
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
        if (!draftConversation && !isClosedGroup(conversation)) {
            prepareConversationActions(conversation, send, attach, image);
        }
    }

    private ImageButton directCallButton(int icon, String label, Models.CallMedia media) {
        ImageButton button = new ImageButton(this);
        button.setImageResource(icon);
        button.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        button.setBackgroundColor(Color.TRANSPARENT);
        button.setContentDescription(label);
        button.setOnClickListener(view -> beginDirectCall(media));
        return button;
    }

    private void beginDirectCall(Models.CallMedia media) {
        Models.Conversation conversation = selectedConversation;
        Session callingSession = session;
        DeviceIdentityManager.DeviceIdentity callingIdentity = identity;
        if (conversation == null || !"DIRECT".equals(conversation.type) || callingSession == null
                || callingIdentity == null || !requireNetworkForAction()) return;
        UUID peer = directConversationPeer(conversation);
        String name = conversationRowTitle(conversation);
        if (!isPendingDirectConversation(conversation.id)) {
            directCalls.start(conversation, peer, name, media, callingSession, callingIdentity);
            return;
        }
        Models.Friend friend = pendingDirectFriend;
        api.createConversation("DIRECT", null, List.of(friend.userId), null, callingSession.userId().toString(),
                new ApiClient.Callback<>() {
                    @Override public void onSuccess(Models.Conversation created) {
                        if (selectedConversation == null || !conversation.id.equals(selectedConversation.id)
                                || !isChatSessionCurrent(callingSession) || !activityResumed) return;
                        refreshConversationCache();
                        directCalls.start(created, friend.userId, name, media, callingSession, callingIdentity);
                    }
                    @Override public void onFailure(ApiClient.ApiFailure failure) {
                        if (!isChatSessionCurrent(callingSession)) return;
                        showFailureToast(failure, "Không thể bắt đầu cuộc gọi.");
                        handleAuthFailure(failure);
                    }
                });
    }

    private void setCallActionsVisible(boolean visible) {
        if (conversationCallActions != null) conversationCallActions.setVisibility(visible ? View.VISIBLE : View.GONE);
    }

    private void prepareConversationActions(Models.Conversation conversation, View send, View attach, View image) {
        if (!networkAvailable || session == null || identity == null) return;
        conversationKeys.ensureCurrent(conversation, session.userId(), identity, new ApiClient.Callback<>() {
            @Override public void onSuccess(ConversationKeyManager.WriteKey key) {
                key.close();
                if (selectedConversation == null || !selectedConversation.id.equals(conversation.id)) return;
                if ("GROUP".equals(conversation.type)) refreshConversationReadiness(conversation, send, attach, image);
                else {
                    send.setEnabled(true);
                    attach.setEnabled(true);
                    image.setEnabled(true);
                }
            }
            @Override public void onFailure(ApiClient.ApiFailure failure) {
                if (selectedConversation == null || !selectedConversation.id.equals(conversation.id)) return;
                send.setEnabled(!"CHAT_FINGERPRINT_CHANGED".equals(failure.code()));
                showFailureToast(failure, "Chưa mở được khóa chat.");
                handleAuthFailure(failure);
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

    private void bindComposerActions(EditText input, View attach, View image, View send) {
        Runnable update = () -> {
            boolean hasMessage = !input.getText().toString().trim().isEmpty();
            attach.setVisibility(hasMessage ? View.GONE : View.VISIBLE);
            image.setVisibility(hasMessage ? View.GONE : View.VISIBLE);
            send.setVisibility(hasMessage ? View.VISIBLE : View.GONE);
        };
        input.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence text, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence text, int start, int before, int count) { }
            @Override public void afterTextChanged(Editable text) { update.run(); }
        });
        update.run();
    }

    private boolean closeConversationEmojiPicker() {
        return conversationEmojiPicker != null && conversationEmojiPicker.close();
    }

    private void showChatAttachmentChoices() {
        if (!requireNetworkForAction()) return;
        new AlertDialog.Builder(this)
                .setItems(new CharSequence[] {"Chọn tệp", "Chọn ảnh hoặc video", "Ảnh/video đã lưu", "Chụp ảnh"}, (dialog, which) -> {
                    if (!requireNetworkForAction()) return;
                    if (which == 0) openDocument("*/*", PICK_FILE);
                    else if (which == 1) openChatGallery();
                    else if (which == 2) openSavedChatMedia();
                    else requestCamera();
                })
                .show();
    }

    private void refreshConversationReadiness(Models.Conversation conversation, View send,
            View attach, View image) {
        if (selectedConversation == null || !selectedConversation.id.equals(conversation.id)
                || isClosedGroup(selectedConversation)) return;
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
                if (isClosedGroup(latest)) {
                    selectedConversation = latest;
                    showClosedGroupHistory();
                    return;
                }
                if (latest != null && latest.keyReady) {
                    runOnUiThread(() -> {
                        if (selectedConversation == null || !selectedConversation.id.equals(conversation.id)) return;
                        conversationReadinessErrorNotified = false;
                        send.setEnabled(true);
                        attach.setEnabled(true);
                        image.setEnabled(true);
                        setChatStatus(realtimeConnected ? "● realtime · khóa đã sẵn sàng" : "○ REST · khóa đã sẵn sàng");
                    });
                } else {
                    runOnUiThread(() -> {
                        if (selectedConversation != null && selectedConversation.id.equals(conversation.id)) {
                            conversationReadinessErrorNotified = false;
                            setChatStatus(conversation.latestSequence > 0
                                    ? "Đang chờ thiết bị thành viên lưu khóa mã hóa…" : "");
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
                        if (!networkAvailable) {
                            send.setEnabled(true);
                            attach.setEnabled(true);
                            image.setEnabled(true);
                            return;
                        }
                        setChatStatus("");
                        if (!conversationReadinessErrorNotified) {
                            conversationReadinessErrorNotified = true;
                            showToast("Chưa kiểm tra được trạng thái khóa.");
                        }
                        mainHandler.postDelayed(() -> refreshConversationReadiness(
                                conversation, send, attach, image), 5000);
                    }
                    handleAuthFailure(failure);
                });
            }
        });
    }

    private void sendTextMessage(Models.Conversation conversation, EditText text, View send) {
        if (isClosedGroup(conversation)) return;
        if (!requireNetworkForAction()) return;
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
        if (isPendingDirectConversation(conversation.id)) {
            createDirectConversationForFirstSend(conversation, sendingSession, send, created -> {
                if (conversationAttachButton != null) conversationAttachButton.setEnabled(!networkAvailable);
                if (conversationImageButton != null) conversationImageButton.setEnabled(!networkAvailable);
                text.setText(plaintext);
                prepareTextSend(created, text, send, plaintext, sendingSession, sendingIdentity);
            });
            return;
        }
        prepareTextSend(conversation, text, send, plaintext, sendingSession, sendingIdentity);
    }

    private void prepareTextSend(Models.Conversation conversation, EditText text, View send, String plaintext,
            Session sendingSession, DeviceIdentityManager.DeviceIdentity sendingIdentity) {
        send.setEnabled(false);
        setChatStatus("Đang chuẩn bị gửi tin nhắn…");
        MessageContext context = replyContext;
        conversationKeys.prepareSend(conversation, sendingSession.userId(), sendingIdentity, false, context != null,
                new ApiClient.Callback<>() {
            @Override public void onSuccess(ConversationKeyManager.PreparedSend prepared) {
                if (selectedConversation != null && selectedConversation.id.equals(conversation.id)) {
                    if (conversationAttachButton != null) conversationAttachButton.setEnabled(true);
                    if (conversationImageButton != null) conversationImageButton.setEnabled(true);
                }
                enqueueEncryptedTextMessage(conversation, text, send, plaintext, context, prepared,
                        sendingSession.userId().toString(), sendingSession.userId(), sendingIdentity.deviceId());
            }
            @Override public void onFailure(ApiClient.ApiFailure failure) {
                send.setEnabled(!"CHAT_FINGERPRINT_CHANGED".equals(failure.code()));
                setChatStatus("");
                showFailureToast(failure);
                handleAuthFailure(failure);
            }
        });
    }

    private boolean isPendingDirectConversation(UUID conversationId) {
        return conversationId != null && conversationId.equals(pendingDirectConversationId)
                && pendingDirectFriend != null;
    }

    private void createDirectConversationForFirstSend(Models.Conversation draft, Session sendingSession,
            View send, Consumer<Models.Conversation> submit) {
        if (!isPendingDirectConversation(draft.id)) return;
        if (pendingDirectCreationInProgress) {
            showToast("Đang mở cuộc trò chuyện.");
            return;
        }
        int generation = conversationViewGeneration;
        UUID recipient = pendingDirectFriend.userId;
        pendingDirectCreationInProgress = true;
        send.setEnabled(false);
        api.createConversation("DIRECT", null, List.of(recipient), null, sendingSession.userId().toString(),
                new ApiClient.Callback<>() {
            @Override
            public void onSuccess(Models.Conversation conversation) {
                runOnUiThread(() -> {
                    if (!isCurrentMessageView(draft, generation, sendingSession)) return;

                    // Promote the open draft in place. Calling showConversation here would rebuild
                    // the entire chat shell and animate a second screen transition on first send.
                    pendingDirectConversationId = null;
                    pendingDirectFriend = null;
                    pendingDirectCreationInProgress = false;
                    selectedConversation = conversation;
                    refreshConversationCache();
                    if (conversationTitle != null) {
                        conversationTitle.setText(conversationRowTitle(conversation));
                    }
                    if (conversationSearchButton != null) {
                        conversationSearchButton.setVisibility(View.VISIBLE);
                    }
                    observeConversationMessages(conversation);
                    observeConversationOutbox(conversation);
                    conversationHistoryHasMore = true;
                    conversationOlderAttemptedBefore = 0;
                    conversationInitialScrollPending = true;
                    loadMessages(conversation, false);

                    submit.accept(conversation);
                });
            }

            @Override
            public void onFailure(ApiClient.ApiFailure failure) {
                runOnUiThread(() -> {
                    if (!isCurrentMessageView(draft, generation, sendingSession)) return;
                    pendingDirectCreationInProgress = false;
                    send.setEnabled(true);
                    showFailureToast(failure, "Không thể mở cuộc trò chuyện.");
                    handleAuthFailure(failure);
                });
            }
        });
    }

    private void enqueueEncryptedTextMessage(Models.Conversation conversation, EditText text, View send,
            String plaintext, MessageContext context, ConversationKeyManager.PreparedSend prepared, String accountId,
            UUID senderUserId, UUID senderDeviceId) {
        cryptoIo.execute(() -> {
            try {
                MessageCrypto.EncryptedPacket packet = encryptTextPacket(conversation.id, senderDeviceId,
                        plaintext, context, prepared);
                runOnUiThread(() -> {
                    if (!accountId.equals(currentAccountId()) || !requireNetworkForAction()) {
                        send.setEnabled(true);
                        return;
                    }
                    chatRepository.enqueueTextMessage(accountId, conversation.id, senderDeviceId,
                        senderUserId, packet, new ChatRepository.Callback<>() {
                            @Override public void onSuccess(Void ignored) {
                                if (plaintext.contentEquals(text.getText().toString().trim())) text.setText("");
                                if (context != null && replyContext == context && text == conversationMessageInput) {
                                    setReplyContext(null);
                                }
                                send.setEnabled(true);
                                if (selectedConversation != null
                                        && selectedConversation.id.equals(conversation.id)) {
                                    setChatStatus("Đang gửi tin nhắn…");
                                }
                                chatRepository.sendOutboxMessage(accountId, packet.clientMessageId(),
                                        new ChatRepository.Callback<>() {
                                        @Override public void onSuccess(Void sent) {
                                            if (selectedConversation != null
                                                    && selectedConversation.id.equals(conversation.id)) {
                                                setChatStatus("");
                                            }
                                        }

                                        @Override public void onFailure(Exception failure) {
                                            if (failure instanceof ApiClient.ApiFailure apiFailure) {
                                                handleAuthFailure(apiFailure);
                                                if (!networkAvailable || "NO_NETWORK".equals(apiFailure.code())) {
                                                    showToast("Không có kết nối mạng");
                                                } else if ("NETWORK_OR_PROTOCOL_ERROR".equals(apiFailure.code())) {
                                                    showToast("Không thể gửi tin nhắn. Hãy kiểm tra kết nối.");
                                                } else showFailureToast(apiFailure);
                                            } else showToast("Không thể gửi tin nhắn. Hãy thử lại.");
                                        }
                                    });
                            }

                            @Override public void onFailure(Exception failure) {
                                send.setEnabled(true);
                                setChatStatus("");
                                showToast("Không thể lưu tin nhắn để gửi.");
                            }
                        });
                });
            } catch (Exception exception) {
                runOnUiThread(() -> {
                    send.setEnabled(true);
                    setChatStatus("");
                    showToast("Không thể mã hóa tin nhắn. Hãy thử lại.");
                });
            }
        });
    }

    private static MessageCrypto.EncryptedPacket encryptTextPacket(UUID conversationId, UUID senderDeviceId,
            String plaintext, MessageContext context, ConversationKeyManager.PreparedSend prepared) throws Exception {
        try (ConversationKeyManager.WriteKey key = prepared.key()) {
            return MessageCrypto.encrypt(conversationId, key.keyId(), senderDeviceId, prepared.messageId(), null,
                    plaintext, prepared.nonces().get(0), key.bytes(),
                    context == null ? null : prepared.nonces().get(1), context == null ? null : context.encode());
        }
    }

    private void openConversationSearch() {
        if (selectedConversation == null) return;
        closeConversationEmojiPicker();
        conversationSearchActive = true;
        setCallActionsVisible(false);
        conversationSearchButton.setContentDescription("Đóng tìm kiếm tin nhắn");
        conversationComposer.setVisibility(View.GONE);
        conversationTitle.setVisibility(View.GONE);
        conversationSearchField.setVisibility(View.VISIBLE);
        conversationTimelineView.setVisibility(View.GONE);
        conversationSearchResults.setVisibility(View.VISIBLE);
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
        setCallActionsVisible(true);
        conversationSearchButton.setContentDescription("Tìm tin nhắn trong cuộc trò chuyện");
        conversationComposer.setVisibility(isClosedGroup(selectedConversation) ? View.GONE : View.VISIBLE);
        conversationSearchQuery = "";
        conversationSearchField.setText("");
        conversationSearchField.setVisibility(View.GONE);
        conversationTitle.setVisibility(View.VISIBLE);
        conversationSearchButton.setVisibility(View.VISIBLE);
        conversationSearchResults.setVisibility(View.GONE);
        conversationTimelineView.setVisibility(View.VISIBLE);
        conversationSearchMessages.clear();
        renderConversationTimeline();
    }

    private void scheduleConversationHistorySearch(String query) {
        conversationSearchQuery = query;
        cancelConversationHistorySearch();
        int generation = ++conversationSearchGeneration;
        conversationSearchMessages.clear();
        renderConversationSearchResults(true);
        if (!conversationSearchActive || query == null || query.trim().isEmpty()) return;
        Models.Conversation conversation = selectedConversation;
        if (conversation == null) return;
        pendingConversationSearch = () -> startConversationHistorySearch(conversation, generation, query);
        mainHandler.postDelayed(pendingConversationSearch, GLOBAL_SEARCH_DEBOUNCE_MS);
    }

    private void startConversationHistorySearch(
            Models.Conversation conversation, int generation, String query) {
        pendingConversationSearch = null;
        String accountId = currentAccountId();
        if (accountId == null || !isCurrentConversationSearch(conversation, generation)) return;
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
                        if (!isCurrentConversationSearch(conversation, generation)) return;
                        handleConversationAccessFailure(failure);
                        callback.onFailure(failure);
                    }
                });
            }

            @Override public void before(long beforeSequence, ChatRepository.Callback<ChatRepository.HistoryPage> callback) {
                chatRepository.loadOlderMessages(accountId, conversation.id, beforeSequence,
                        new ChatRepository.Callback<>() {
                            @Override public void onSuccess(ChatRepository.HistoryPage page) {
                                if (!isCurrentConversationSearch(conversation, generation)) return;
                                if (page != null) handleConversationAccessFailure(page.refreshFailure);
                                callback.onSuccess(page);
                            }

                            @Override public void onFailure(Exception failure) {
                                if (!isCurrentConversationSearch(conversation, generation)) return;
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
                    if (!update.complete) return;
                    conversationSearchMessages.clear();
                    for (ConversationHistorySearch.Match match : update.matches) {
                        if (!isMessageRecalled(match.message)) conversationSearchMessages.add(match);
                    }
                    renderConversationSearchResults(false);
                    if (update.partial) {
                        showToast("Một phần lịch sử chưa thể tìm kiếm.");
                    }
                }));
        conversationHistorySearch.start();
    }

    private void processConversationSearchPage(Models.Conversation conversation, int generation,
            List<Models.WireMessage> page, String normalizedQuery,
            ConversationHistorySearch.Callback callback) {
        Map<UUID, byte[]> keys = new LinkedHashMap<>();
        ensureSearchHistoryKeys(conversation, generation, page, 0, keys, () -> cryptoIo.execute(() -> {
            ArrayList<ConversationHistorySearch.Match> matches = new ArrayList<>();
            int unreadable = 0;
            try {
                if (!isCurrentConversationSearch(conversation, generation)) return;
                for (DecryptedMessage message : decryptMessages(conversation, page, keys)) {
                    if (message.wire.isRecalled()) continue;
                    if (message.decryptionFailed) {
                        unreadable++;
                        continue;
                    }
                    String searchable = searchMessageText(message);
                    if (ConversationHistorySearch.containsNormalizedQuery(searchable, normalizedQuery)) {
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
            List<Models.WireMessage> messages, int index, Map<UUID, byte[]> keys, Runnable completion) {
        if (!isCurrentConversationSearch(conversation, generation)) {
            for (byte[] key : keys.values()) if (key != null) java.util.Arrays.fill(key, (byte) 0);
            return;
        }
        while (index < messages.size()) {
            Models.WireMessage message = messages.get(index);
            if (!message.isRecalled() && message.callHistory == null && !keys.containsKey(message.keyId)) break;
            index++;
        }
        if (index >= messages.size()) {
            completion.run();
            return;
        }
        Models.WireMessage message = messages.get(index);
        int nextIndex = index + 1;
        conversationKeys.keyForId(conversation.id, message.keyId, identity,
                new ApiClient.Callback<>() {
                    @Override public void onSuccess(byte[] rootKey) {
                        keys.put(message.keyId, rootKey);
                        ensureSearchHistoryKeys(conversation, generation, messages, nextIndex, keys, completion);
                    }

                    @Override public void onFailure(ApiClient.ApiFailure failure) {
                        keys.put(message.keyId, null);
                        handleAuthFailure(failure);
                        ensureSearchHistoryKeys(conversation, generation, messages, nextIndex, keys, completion);
                    }
                });
    }

    private String searchMessageText(DecryptedMessage message) {
        if (!"ATTACHMENT".equals(message.wire.packetKind)) return message.plaintext;
        Models.AttachmentReference meta = attachmentMeta(message.plaintext, message.wire);
        return meta == null ? "" : meta.name();
    }

    private String searchSenderName(Models.WireMessage message, Models.Conversation conversation) {
        if (conversation == null) return "Thành viên";
        if (isOwnMessage(message)) return "Bạn";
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

    private void renderConversationSearchResults(boolean resetPosition) {
        if (!conversationSearchActive || conversationSearchAdapter == null) return;
        conversationSearchAdapter.notifyDataSetChanged();
        if (resetPosition && conversationSearchResults != null) conversationSearchResults.setSelection(0);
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
        if (conversation == null || accountId == null || selected == null || isMessageRecalled(selected.message)) return;
        clearReplyJump();
        int contextGeneration = enterConversationHistoryContext();
        pendingConversationHighlightSequence = selected.message.sequenceNumber;
        chatRepository.loadMessageContext(accountId, conversation.id, selected.message.sequenceNumber,
                new ChatRepository.Callback<>() {
                    @Override public void onSuccess(List<Models.WireMessage> messages) {
                        if (contextGeneration != conversationViewGeneration || selectedConversation == null
                                || !selectedConversation.id.equals(conversation.id) || !conversationHistoryContextMode) return;
                        if (messages == null || messages.isEmpty()) {
                            setChatStatus("Không tìm thấy vùng tin đã lưu. Chạm để về tin mới nhất.");
                            return;
                        }
                        ensureHistoryKeys(conversation, false, List.copyOf(messages), 0,
                                new LinkedHashMap<>(), contextGeneration);
                    }

                    @Override public void onFailure(Exception failure) {
                        if (contextGeneration == conversationViewGeneration && selectedConversation != null
                                && selectedConversation.id.equals(conversation.id)) {
                            setChatStatus("Chưa mở được đoạn lịch sử đã lưu.");
                        }
                    }
                });
    }

    private int enterConversationHistoryContext() {
        cancelConversationHistorySearch();
        conversationSearchGeneration++;
        hideSoftKeyboard(conversationSearchField);
        conversationSearchActive = false;
        setCallActionsVisible(true);
        conversationSearchQuery = "";
        conversationSearchField.setText("");
        conversationSearchField.setVisibility(View.GONE);
        conversationTitle.setVisibility(View.VISIBLE);
        conversationComposer.setVisibility(isClosedGroup(selectedConversation) ? View.GONE : View.VISIBLE);
        conversationSearchButton.setContentDescription("Tìm tin nhắn trong cuộc trò chuyện");
        conversationSearchResults.setVisibility(View.GONE);
        conversationTimelineView.setVisibility(View.VISIBLE);
        conversationSearchMessages.clear();
        conversationHistoryContextMode = true;
        conversationViewGeneration++;
        pendingConversationHighlightSequence = 0;
        conversationInitialScrollPending = false;
        conversationMessages.clear();
        lastRenderedFirstSequence = 0;
        lastRenderedLastSequence = 0;
        setConversationContextStatus();
        return conversationViewGeneration;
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
        clearReplyJump();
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

    private void mergeMessagesBySequence(List<DecryptedMessage> destination, List<DecryptedMessage> updates) {
        Map<Long, DecryptedMessage> bySequence = new java.util.TreeMap<>();
        for (DecryptedMessage existing : destination) bySequence.put(existing.wire.sequenceNumber, existing);
        for (DecryptedMessage update : updates) {
            DecryptedMessage existing = bySequence.get(update.wire.sequenceNumber);
            if (existing != null && existing.wire.id.equals(update.wire.id) && existing.wire.isRecalled()) continue;
            String at = recalledMessages.get(update.wire.id);
            bySequence.put(update.wire.sequenceNumber, at == null ? update : asRecalled(update, at));
        }
        destination.clear();
        destination.addAll(bySequence.values());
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
        conversationRecallsSource = chatRepository.observeMessageRecalls(accountId, conversation.id);
        conversationRecallsObserver = recalls -> {
            if (selectedConversation != null && selectedConversation.id.equals(conversation.id) && recalls != null) {
                applyConversationRecalls(recalls);
            }
        };
        conversationRecallsSource.observeForever(conversationRecallsObserver);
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

    private void applyConversationRecalls(List<Models.MessageRecall> recalls) {
        boolean changed = false;
        for (Models.MessageRecall recall : recalls) {
            UUID id = recall.messageId();
            if (recalledMessages.putIfAbsent(id, recall.recalledAt()) != null) continue;
            if (session != null && selectedConversation != null) {
                removeRecalledVideo(session, selectedConversation.id, id);
            }
            changed = true;
            messageReactions.remove(id);
            pendingMessageReactions.remove(id);
            pendingReactionRefreshes.remove(id);
            if (id.equals(replyTargetMessageId)) setReplyContext(null);
            if (id.equals(messageActionsTarget) && messageActionsDialog != null) messageActionsDialog.dismiss();
            if (imageAttachmentDialog != null && id.equals(imageAttachmentDialog.messageId())) {
                dismissImageAttachment();
            }
        }
        if (!changed) return;
        conversationMessages.replaceAll(message -> {
            String at = recalledMessages.get(message.wire.id);
            return at == null ? message : asRecalled(message, at);
        });
        if (conversationSearchActive) {
            conversationSearchMessages.removeIf(match -> isMessageRecalled(match.message));
            renderConversationSearchResults(false);
        } else {
            renderConversationTimeline();
        }
    }

    private void removeRecalledVideo(Session owner, UUID conversation, UUID message) {
        videoAttachmentCache.forgetMessage(owner.userId(), owner.deviceId(), conversation, message);
        if (videoAttachmentDialog != null && message.equals(videoAttachmentDialog.messageId())) {
            dismissVideoAttachment();
        }
    }

    private boolean isMessageRecalled(Models.WireMessage wire) {
        return wire.isRecalled() || recalledMessages.containsKey(wire.id);
    }

    private DecryptedMessage asRecalled(DecryptedMessage message, String at) {
        if (message.wire.isRecalled()) return message;
        for (UUID attachmentId : message.wire.attachmentIds) attachmentPreviews.remove(attachmentId);
        return new DecryptedMessage(message.wire.recalled(at), "");
    }

    private void observeConversationOutbox(Models.Conversation conversation) {
        String accountId = currentAccountId();
        if (accountId == null) return;
        conversationAttachmentUploadsSource = chatRepository.observeAttachmentUploads(accountId, conversation.id);
        conversationAttachmentUploadsObserver = rows -> {
            if (selectedConversation == null || !selectedConversation.id.equals(conversation.id)
                    || !accountId.equals(currentAccountId())) return;
            conversationAttachmentUploads = rows == null ? List.of() : List.copyOf(rows);
            if (networkAvailable && session != null) {
                for (AttachmentUploadEntity upload : conversationAttachmentUploads) {
                    if (!upload.senderDeviceId.equals(session.deviceId().toString())
                            || activeAttachmentUploads.containsKey(upload.clientMessageId)
                            || !checkedInterruptedUploads.add(upload.clientMessageId)) continue;
                    api.abortAttachment(UUID.fromString(upload.attachmentId), upload.accountId, new ApiClient.Callback<>() {
                        @Override public void onSuccess(Void ignored) { }
                        @Override public void onFailure(ApiClient.ApiFailure failure) {
                            checkedInterruptedUploads.remove(upload.clientMessageId);
                        }
                    });
                }
            }
            renderConversationTimeline();
        };
        conversationAttachmentUploadsSource.observeForever(conversationAttachmentUploadsObserver);
        conversationOutboxSource = chatRepository.observeOutbox(accountId, conversation.id);
        conversationOutboxObserver = rows -> {
            List<MessageOutboxEntity> safeRows = rows == null ? List.of() : List.copyOf(rows);
            cryptoIo.execute(() -> {
                ArrayList<DecryptedMessage> decrypted = new ArrayList<>();
                for (MessageOutboxEntity row : safeRows) {
                    byte[] key = null;
                    try {
                        Models.WireMessage wire = row.toPendingWireMessage();
                        key = conversationKeys.loadLocal(conversation.id, wire.keyId, identity, UUID.fromString(accountId));
                        String plaintext = decryptChatPacket(conversation.id, wire, key);
                        decrypted.add(new DecryptedMessage(wire, plaintext, true, row.state, false,
                                decryptMessageContext(conversation.id, wire, key)));
                    } catch (Exception exception) {
                        decrypted.add(new DecryptedMessage(row.toPendingWireMessage(), "", true, row.state, true));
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
        boolean staleKeyWaiting = false;
        for (MessageOutboxEntity row : rows) {
            if (MessageOutboxEntity.WAITING_FOR_KEY_REFRESH.equals(row.state)
                    && (cachedConversation.keyId == null || row.keyId.equals(cachedConversation.keyId.toString()))) {
                staleKeyWaiting = true;
                break;
            }
        }
        if (!staleKeyWaiting) return;
        String refreshKey = accountId + ":" + cachedConversation.id + ":" + cachedConversation.keyId;
        if (!refreshedStaleOutboxKeys.add(refreshKey)) return;
        chatRepository.syncConversations(accountId, new ChatRepository.Callback<>() {
            @Override public void onSuccess(List<Models.Conversation> ignored) {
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
                refreshedStaleOutboxKeys.remove(refreshKey);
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
            List<Models.WireMessage> messages, int index, Map<UUID, byte[]> keys, int viewGeneration) {
        if (viewGeneration != conversationViewGeneration) {
            zeroHistoryKeys(keys);
            return;
        }
        while (index < messages.size()) {
            Models.WireMessage message = messages.get(index);
            if (!message.isRecalled() && message.callHistory == null && !keys.containsKey(message.keyId)) break;
            index++;
        }
        if (index >= messages.size()) {
            cryptoIo.execute(() -> decryptAndRender(conversation, append, messages, keys, viewGeneration));
            return;
        }
        Models.WireMessage message = messages.get(index);
        int nextIndex = index + 1;
        conversationKeys.keyForId(conversation.id, message.keyId, identity,
                new ApiClient.Callback<>() {
                    @Override
                    public void onSuccess(byte[] rootKey) {
                        keys.put(message.keyId, rootKey);
                        ensureHistoryKeys(conversation, append, messages, nextIndex, keys, viewGeneration);
                    }

                    @Override
                    public void onFailure(ApiClient.ApiFailure failure) {
                        if (viewGeneration != conversationViewGeneration) {
                            zeroHistoryKeys(keys);
                            return;
                        }
                        keys.put(message.keyId, null);
                        ensureHistoryKeys(conversation, append, messages, nextIndex, keys, viewGeneration);
                        handleAuthFailure(failure);
                    }
                });
    }

    private static void zeroHistoryKeys(Map<UUID, byte[]> keys) {
        for (byte[] key : keys.values()) if (key != null) java.util.Arrays.fill(key, (byte) 0);
        keys.clear();
    }

    private void decryptAndRender(Models.Conversation conversation, boolean append,
            List<Models.WireMessage> messages, Map<UUID, byte[]> conversationKeyByVersion, int viewGeneration) {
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
            mergeMessagesBySequence(conversationMessages, decrypted);
            lastMessageSequence = Math.max(lastMessageSequence, finalNewest);
            if (!conversationHistoryContextMode) {
                setChatStatus(realtimeConnected ? "● realtime · đã đồng bộ" : "○ REST · đã đồng bộ");
            }
            if (conversationSearchActive) renderConversationSearchResults(false);
            else renderConversationTimeline();
            requestMessageReactions(messageIds(decrypted), false);
        });
    }

    private List<DecryptedMessage> decryptMessages(Models.Conversation conversation,
            List<Models.WireMessage> messages, Map<UUID, byte[]> conversationKeyByVersion) {
        List<DecryptedMessage> decrypted = new ArrayList<>();
        for (Models.WireMessage message : messages) {
            if (message.isRecalled() || message.callHistory != null) {
                decrypted.add(new DecryptedMessage(message, ""));
                continue;
            }
            String plaintext;
            MessageContext context = null;
            boolean decryptionFailed = false;
            try {
                byte[] key = conversationKeyByVersion.get(message.keyId);
                plaintext = decryptChatPacket(conversation.id, message, key);
                context = decryptMessageContext(conversation.id, message, key);
            } catch (Exception exception) {
                plaintext = "";
                decryptionFailed = true;
            }
            decrypted.add(new DecryptedMessage(message, plaintext, false, null, decryptionFailed, context));
        }
        return decrypted;
    }

    private static String decryptChatPacket(UUID conversationId, Models.WireMessage message, byte[] key) throws Exception {
        return MessageCrypto.decrypt(conversationId, message.keyId, message.senderDeviceId,
                message.clientMessageId, message.packetKind, message.attachmentIds, message.nonce, message.ciphertext, key);
    }

    private static MessageContext decryptMessageContext(UUID conversationId, Models.WireMessage message, byte[] key) {
        if (message.contextNonce == null || message.contextCiphertext == null) return null;
        try {
            return MessageContext.decode(MessageCrypto.decryptContext(conversationId, message.keyId,
                    message.senderDeviceId, message.clientMessageId, message.nonce, message.contextNonce,
                    message.contextCiphertext, key));
        } catch (Exception invalidContext) {
            return null;
        }
    }

    private void markVisibleConversationRead() {
        ListView timeline = conversationTimelineView;
        Models.Conversation conversation = selectedConversation;
        String accountId = currentAccountId();
        if (!activityResumed || !hasWindowFocus() || timeline == null || !timeline.isShown()
                || conversation == null || accountId == null || conversationSearchActive
                || conversationHistoryContextMode || conversationInitialScrollPending) return;

        int lastVisible = Math.min(timeline.getLastVisiblePosition(), conversationTimelineRows.size() - 1);
        for (int index = lastVisible; index >= Math.max(0, timeline.getFirstVisiblePosition()); index--) {
            TimelineRow row = conversationTimelineRows.get(index);
            if (row.dateHeader || row.message == null || row.message.pending) continue;
            long sequence = row.message.wire.sequenceNumber;
            if (sequence <= lastQueuedReadSequence) return;
            lastQueuedReadSequence = sequence;
            chatRepository.markConversationRead(accountId, conversation.id, sequence, networkAvailable);
            return;
        }
    }

    private void renderConversationTimeline() {
        if (conversationTimelineView == null || conversationTimelineAdapter == null || conversationSearchActive) return;
        List<DecryptedMessage> timeline = visibleConversationMessages();
        List<TimelineRow> previousRows = new ArrayList<>(conversationTimelineRows);
        int previousFirstVisible = conversationTimelineView.getFirstVisiblePosition();
        View previousAnchorView = conversationTimelineView.getChildAt(0);
        // setSelectionFromTop measures from the padded edge of the list.
        int previousAnchorOffset = previousAnchorView == null ? 0
                : previousAnchorView.getTop() - conversationTimelineView.getListPaddingTop();
        String previousAnchorKey = previousFirstVisible >= 0 && previousFirstVisible < previousRows.size()
                ? previousRows.get(previousFirstVisible).key : null;
        UUID renderedConversationId = selectedConversation == null ? null : selectedConversation.id;
        long previousFirstSequence = lastRenderedFirstSequence;
        long previousLastSequence = lastRenderedLastSequence;
        int previousPendingCount = lastRenderedPendingCount;
        boolean wasNearBottom = conversationTimelineView.getCount() == 0
                || conversationTimelineView.getLastVisiblePosition() >= conversationTimelineView.getCount() - 2;
        ListView renderedTimelineView = conversationTimelineView;
        int renderedViewGeneration = conversationViewGeneration;
        long firstSequence = conversationMessages.stream()
                .mapToLong(message -> message.wire.sequenceNumber).filter(sequence -> sequence > 0)
                .min().orElse(0);
        long lastSequence = conversationMessages.stream()
                .mapToLong(message -> message.wire.sequenceNumber).filter(sequence -> sequence > 0)
                .max().orElse(0);
        int pendingCount = 0;
        for (DecryptedMessage message : timeline) {
            if (message.pending) pendingCount++;
        }
        final int renderedPendingCount = pendingCount;
        boolean wasEmpty = previousLastSequence == 0 && previousPendingCount == 0;
        boolean prependedOlderHistory = previousFirstSequence > 0
                && firstSequence > 0 && firstSequence < previousFirstSequence;
        conversationTimelineRows.clear();
        if (timeline.isEmpty()) {
            lastRenderedFirstSequence = 0;
            lastRenderedLastSequence = 0;
            lastRenderedPendingCount = 0;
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
        if (isClosedGroup(selectedConversation) && !conversationHistoryContextMode) {
            conversationTimelineRows.add(TimelineRow.groupClosed());
        }
        ReplyJump jumpToScroll = replyJump != null && replyJump.scrollOnRender ? replyJump : null;
        conversationTimelineAdapter.notifyDataSetChanged();
        renderedTimelineView.post(() -> {
            if (renderedViewGeneration != conversationViewGeneration
                    || renderedTimelineView != conversationTimelineView
                    || renderedConversationId == null || selectedConversation == null
                    || !renderedConversationId.equals(selectedConversation.id)) return;
            if (jumpToScroll != null) {
                if (jumpToScroll == replyJump && jumpToScroll.scrollOnRender
                        && scrollTimelineToSequence(jumpToScroll.target.sequenceNumber(), false)) {
                    jumpToScroll.scrollOnRender = false;
                }
                return;
            }
            if (pendingConversationHighlightSequence > 0) {
                scrollTimelineToSequence(pendingConversationHighlightSequence, true);
                pendingConversationHighlightSequence = 0;
                return;
            } else if (conversationInitialScrollPending && !conversationTimelineRows.isEmpty()) {
                conversationInitialScrollPending = false;
                scrollTimelineToBottom(renderedTimelineView, renderedViewGeneration, renderedConversationId);
                return;
            }
            if (prependedOlderHistory) {
                int anchorPosition = indexOfTimelineKey(previousAnchorKey);
                if (anchorPosition >= 0) renderedTimelineView.setSelectionFromTop(anchorPosition, previousAnchorOffset);
            } else if (wasEmpty || (wasNearBottom && (lastSequence > previousLastSequence
                    || renderedPendingCount > previousPendingCount))) {
                scrollTimelineToBottom(renderedTimelineView, renderedViewGeneration, renderedConversationId);
            } else if (previousAnchorKey != null) {
                int anchorPosition = indexOfTimelineKey(previousAnchorKey);
                if (anchorPosition >= 0) renderedTimelineView.setSelectionFromTop(anchorPosition, previousAnchorOffset);
            }
        });
    }

    private void scrollTimelineToBottom(ListView timelineView, int viewGeneration, UUID conversationId) {
        if (timelineView == null || conversationTimelineAdapter == null) return;
        int lastPosition = conversationTimelineAdapter.getCount() - 1;
        if (lastPosition < 0) return;
        android.view.ViewTreeObserver.OnGlobalLayoutListener alignLatestMessage = new android.view.ViewTreeObserver.OnGlobalLayoutListener() {
            @Override public void onGlobalLayout() {
                android.view.ViewTreeObserver observer = timelineView.getViewTreeObserver();
                if (observer.isAlive()) observer.removeOnGlobalLayoutListener(this);
                if (viewGeneration != conversationViewGeneration || timelineView != conversationTimelineView
                        || selectedConversation == null || !conversationId.equals(selectedConversation.id)) return;
                int currentLastPosition = conversationTimelineAdapter.getCount() - 1;
                if (currentLastPosition < 0) return;
                int childIndex = currentLastPosition - timelineView.getFirstVisiblePosition();
                if (childIndex < 0 || childIndex >= timelineView.getChildCount()) {
                    timelineView.smoothScrollToPosition(currentLastPosition);
                    return;
                }
                View lastRow = timelineView.getChildAt(childIndex);
                int bottomAlignedTop = timelineView.getHeight() - timelineView.getPaddingBottom() - lastRow.getHeight();
                timelineView.setSelectionFromTop(currentLastPosition, bottomAlignedTop);
            }
        };
        timelineView.getViewTreeObserver().addOnGlobalLayoutListener(alignLatestMessage);
        timelineView.setSelection(lastPosition);
    }

    private int indexOfTimelineKey(String key) {
        if (key == null) return -1;
        for (int index = 0; index < conversationTimelineRows.size(); index++) {
            if (key.equals(conversationTimelineRows.get(index).key)) return index;
        }
        return -1;
    }

    private boolean scrollTimelineToSequence(long sequence, boolean highlight) {
        int targetIndex = -1;
        for (int index = 0; index < conversationTimelineRows.size(); index++) {
            TimelineRow row = conversationTimelineRows.get(index);
            if (!row.dateHeader && row.message != null && row.message.wire.sequenceNumber == sequence) {
                targetIndex = index;
                break;
            }
        }
        if (targetIndex < 0) return false;
        int selectedIndex = targetIndex;
        conversationTimelineView.setSelection(selectedIndex);
        if (!highlight) return true;
        conversationTimelineView.post(() -> {
            int childIndex = selectedIndex - conversationTimelineView.getFirstVisiblePosition();
            if (childIndex < 0 || childIndex >= conversationTimelineView.getChildCount()) return;
            View child = conversationTimelineView.getChildAt(childIndex);
            child.setAlpha(0.55f);
            child.animate().alpha(1f).setDuration(450).start();
        });
        return true;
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
            if ("group:closed".equals(row.key)) {
                TextView badge = new TextView(MainActivity.this);
                badge.setText(row.emptyText);
                badge.setTextColor(Color.WHITE);
                badge.setTextSize(12);
                badge.setGravity(Gravity.CENTER);
                badge.setPadding(Ui.dp(MainActivity.this, 12), Ui.dp(MainActivity.this, 4),
                        Ui.dp(MainActivity.this, 12), Ui.dp(MainActivity.this, 4));
                GradientDrawable background = new GradientDrawable();
                background.setColor(Color.rgb(164, 173, 169));
                background.setCornerRadius(Ui.dp(MainActivity.this, 16));
                badge.setBackground(background);
                LinearLayout.LayoutParams params = Ui.wrap();
                params.gravity = Gravity.CENTER_HORIZONTAL;
                params.topMargin = Ui.dp(MainActivity.this, 8);
                params.bottomMargin = Ui.dp(MainActivity.this, 8);
                return badgeWithParams(badge, params);
            }
            TextView empty = Ui.muted(MainActivity.this, row.emptyText);
            empty.setMinHeight(Ui.dp(MainActivity.this, 72));
            empty.setGravity(Gravity.CENTER_VERTICAL);
            empty.setPadding(Ui.dp(MainActivity.this, 16), 0, Ui.dp(MainActivity.this, 16), 0);
            return empty;
        }
    }

    private List<DecryptedMessage> visibleConversationMessages() {
        LinkedHashMap<String, DecryptedMessage> byClientMessageId = new LinkedHashMap<>();
        for (DecryptedMessage message : conversationMessages) {
            String key = message.wire.callHistory == null
                    ? message.wire.clientMessageId.toString() : "call:" + message.wire.id;
            byClientMessageId.put(key, message);
        }
        if (!conversationHistoryContextMode && !isClosedGroup(selectedConversation)) {
            for (DecryptedMessage message : pendingConversationMessages) {
                byClientMessageId.putIfAbsent(message.wire.clientMessageId.toString(), message);
            }
            for (AttachmentUploadEntity upload : conversationAttachmentUploads) {
                // Interrupted upload receipts are retained for cleanup outside the timeline.
                if (!activeAttachmentUploads.containsKey(upload.clientMessageId)) continue;
                byClientMessageId.putIfAbsent(upload.clientMessageId, new DecryptedMessage(upload));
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
        TextView badge = messageBadge(formatMessageDate(message), 12, 4);
        LinearLayout.LayoutParams params = Ui.wrap();
        params.gravity = Gravity.CENTER_HORIZONTAL;
        params.topMargin = Ui.dp(this, 8);
        params.bottomMargin = Ui.dp(this, 8);
        return badgeWithParams(badge, params);
    }

    private TextView compactMessageBadge(String text) {
        return messageBadge(text, 8, 2);
    }

    private TextView messageBadge(String text, int horizontalPaddingDp, int verticalPaddingDp) {
        TextView badge = new TextView(this);
        badge.setText(text);
        badge.setTextColor(Color.WHITE);
        badge.setTextSize(12);
        badge.setGravity(Gravity.CENTER);
        int horizontalPadding = Ui.dp(this, horizontalPaddingDp);
        int verticalPadding = Ui.dp(this, verticalPaddingDp);
        badge.setPadding(horizontalPadding, verticalPadding, horizontalPadding, verticalPadding);
        badge.setClickable(false);
        badge.setLongClickable(false);
        badge.setFocusable(false);
        GradientDrawable background = new GradientDrawable();
        background.setColor(Color.rgb(164, 173, 169));
        background.setCornerRadius(Ui.dp(this, 16));
        badge.setBackground(background);
        return badge;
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
        if (message.attachmentUpload != null) return attachmentUploadBubble(message);
        LinearLayout outer = Ui.row(this, 0);
        bindMessageBubble(outer, message);
        return outer;
    }

    private void bindMessageBubble(LinearLayout outer, DecryptedMessage message) {
        boolean own = isOwnMessage(message.wire);
        boolean recalled = isMessageRecalled(message.wire);
        Models.Conversation conversation = selectedConversation;
        boolean groupChat = conversation != null && "GROUP".equals(conversation.type);
        boolean groupIncoming = groupChat && !own;
        String senderName = messageSenderName(message, conversation);
        String avatarName = avatarNameForMessage(message, senderName);
        outer.setGravity(own ? Gravity.END : Gravity.START);
        outer.setPadding(0, Ui.dp(this, 4), 0, Ui.dp(this, 4));
        View avatar = own ? null : messageAvatar(message, avatarName);
        LinearLayout.LayoutParams avatarParams = new LinearLayout.LayoutParams(Ui.dp(this, 36), Ui.dp(this, 36));
        avatarParams.gravity = Gravity.TOP;
        avatarParams.rightMargin = Ui.dp(this, 8);
        LinearLayout content = Ui.column(this, 3);
        content.setGravity(own ? Gravity.END : Gravity.START);
        int maxWidth = Math.max(Ui.dp(this, 172), getResources().getDisplayMetrics().widthPixels - Ui.dp(this, 112));
        String sentTime = formatMessageTime(message);
        if (message.wire.callHistory != null) {
            content.addView(callHistoryCard(message.wire.callHistory, own, maxWidth), Ui.wrap());
            addMessageTime(content, sentTime, own, true);
            if (avatar != null) {
                outer.addView(avatar, avatarParams);
            }
            outer.addView(content, Ui.wrap());
            outer.setTag(message.wire.sequenceNumber);
            return;
        }
        Models.AttachmentReference attachment = !recalled && !message.decryptionFailed && "ATTACHMENT".equals(message.wire.packetKind)
                ? attachmentMeta(message.plaintext, message.wire) : null;
        boolean video = attachment != null && isVideoAttachment(attachment);
        boolean image = attachment != null && !video && isImageAttachment(attachment);
        boolean media = image || video;
        MessageContext context = recalled ? null : message.context;
        boolean hasContext = context != null && (context.quote() != null || context.forwarded());

        LinearLayout bubble = Ui.column(this, 0);
        if (!media) {
            bubble.setBackgroundResource(own ? R.drawable.bg_message_self : R.drawable.bg_message_other);
            if (attachment != null && !groupIncoming && !hasContext) {
                int inset = Ui.dp(this, 8);
                bubble.setPadding(inset, inset, inset, inset);
            }
        }
        int payloadMaxWidth = Math.max(Ui.dp(this, 120),
                maxWidth - bubble.getPaddingLeft() - bubble.getPaddingRight());
        if (groupIncoming) {
            TextView senderLabel = media ? compactMessageBadge(senderName) : Ui.muted(this, senderName);
            LinearLayout.LayoutParams senderParams = Ui.wrap();
            if (media) {
                senderParams.gravity = Gravity.LEFT;
            } else {
                senderLabel.setTextSize(12);
                senderLabel.setTextColor(getColor(R.color.primary_dark));
            }
            senderLabel.setMaxWidth(payloadMaxWidth);
            senderLabel.setMaxLines(1);
            senderLabel.setEllipsize(android.text.TextUtils.TruncateAt.END);
            bubble.addView(senderLabel, senderParams);
        }
        View quotedMessageCard = null;
        if (hasContext && context.quote() != null) {
            MessageContext.Quote quoted = context.quote();
            quotedMessageCard = quoteCard(quoted, own && !media, payloadMaxWidth);
            if (conversation != null) {
                quotedMessageCard.setContentDescription("Mở tin nhắn gốc của " + quoted.author() + ". " + quoted.excerpt());
                quotedMessageCard.setOnClickListener(view -> openQuotedMessage(conversation, message, quoted));
            }
            quotedMessageCard.measure(View.MeasureSpec.makeMeasureSpec(payloadMaxWidth, View.MeasureSpec.AT_MOST),
                    View.MeasureSpec.UNSPECIFIED);
            int quoteWidth = bubble.getPaddingLeft() + quotedMessageCard.getMeasuredWidth() + bubble.getPaddingRight();
            bubble.setMinimumWidth(Math.min(maxWidth, quoteWidth));
            LinearLayout.LayoutParams quoteParams = Ui.matchWidthWrap();
            if (bubble.getChildCount() > 0) quoteParams.topMargin = Ui.dp(this, 4);
            bubble.addView(quotedMessageCard, quoteParams);
        }

        View payload;
        if (attachment != null) {
            payload = attachmentMessageContent(message.wire, attachment, own, payloadMaxWidth);
        } else {
            TextView textBubble = Ui.body(this, displayMessageText(message));
            if (recalled || message.decryptionFailed) {
                textBubble.setTypeface(textBubble.getTypeface(), android.graphics.Typeface.ITALIC);
            }
            textBubble.setTextSize(16);
            textBubble.setTextColor(own ? Color.WHITE : getColor(R.color.ink));
            textBubble.setMaxWidth(payloadMaxWidth);
            payload = textBubble;
        }
        LinearLayout footer = Ui.row(this, 0);
        TextView reactionSummary = recalled ? null : addReactionSummary(footer, message.wire.id);
        boolean canReact = conversation != null && !isClosedGroup(conversation);
        boolean showQuickReaction = canReact && !recalled && !conversationHistoryContextMode
                && !message.pending && !message.decryptionFailed;
        if (showQuickReaction) {
            addQuickReaction(footer, message.wire.id, code -> addMessageReaction(conversation, message.wire.id, code));
        }
        boolean hasReactions = footer.getChildCount() > 0;
        int avatarSpace = avatarParams.width + avatarParams.rightMargin;
        LinearLayout.LayoutParams footerParams = null;
        LinearLayout.LayoutParams payloadParams = Ui.wrap();
        LinearLayout.LayoutParams mediaFooterParams = null;
        if (bubble.getChildCount() > 0) payloadParams.topMargin = Ui.dp(this, 4);
        if (media && hasReactions) {
            payload.measure(View.MeasureSpec.makeMeasureSpec(payloadMaxWidth, View.MeasureSpec.AT_MOST),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
            LinearLayout mediaAndReactions = Ui.column(this, 0);
            mediaAndReactions.addView(payload, Ui.wrap());
            int mediaWidth = Math.max(Ui.dp(this, QUICK_REACTION_SIZE_DP), payload.getMeasuredWidth());
            mediaFooterParams = overlayReactionParams(footer, mediaWidth, own ? maxWidth : mediaWidth + avatarSpace);
            if (mediaFooterParams.leftMargin < 0) {
                mediaAndReactions.setClipChildren(false);
                bubble.setClipChildren(false);
            }
            mediaAndReactions.addView(footer, mediaFooterParams);
            bubble.addView(mediaAndReactions, payloadParams);
        } else {
            bubble.addView(payload, payloadParams);
        }
        TextView timestamp = addMessageTime(bubble, sentTime, own, media);
        if (mediaFooterParams != null) {
            timestamp.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED);
            int requiredWidth = timestamp.getMeasuredWidth() + mediaFooterParams.width + Ui.dp(this, 4);
            if (requiredWidth <= payload.getMeasuredWidth()) {
                LinearLayout.LayoutParams timestampParams = (LinearLayout.LayoutParams) timestamp.getLayoutParams();
                timestampParams.topMargin -= footer.getMeasuredHeight() + mediaFooterParams.topMargin;
                timestamp.setLayoutParams(timestampParams);
            }
        }
        if (hasReactions && !media) {
            if (showQuickReaction) {
                timestamp.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED);
                int timeAndButtonWidth = bubble.getPaddingLeft() + timestamp.getMeasuredWidth()
                        + Ui.dp(this, 4) + Ui.dp(this, QUICK_REACTION_SIZE_DP);
                bubble.setMinimumWidth(Math.max(bubble.getMinimumWidth(), Math.min(maxWidth, timeAndButtonWidth)));
            }
            bubble.measure(View.MeasureSpec.makeMeasureSpec(maxWidth, View.MeasureSpec.AT_MOST),
                    View.MeasureSpec.UNSPECIFIED);
            int bubbleWidth = bubble.getMeasuredWidth();
            footerParams = overlayReactionParams(footer, bubbleWidth, own ? maxWidth : bubbleWidth + avatarSpace);
            if (reactionSummary != null) {
                int footerHeight = footer.getMeasuredHeight();
                int summaryHeight = reactionSummary.getMeasuredHeight();
                int summaryTop = (footerHeight - summaryHeight) / 2;
                int drop = -footerParams.topMargin - summaryTop - bubble.getPaddingBottom();
                if (drop > 0) {
                    reactionSummary.setTranslationY(drop);
                    footerParams.bottomMargin = Math.max(0, summaryTop + summaryHeight + drop - footerHeight);
                    footer.setClipChildren(false);
                    content.setClipChildren(false);
                }
            }
        }
        if ((footerParams != null && footerParams.leftMargin < 0)
                || (mediaFooterParams != null && mediaFooterParams.leftMargin < 0)) {
            content.setClipChildren(false);
            outer.setClipChildren(false);
        }
        content.addView(bubble, Ui.wrap());
        if (footerParams != null) {
            content.addView(footer, footerParams);
        }
        if (message.pending && (MessageOutboxEntity.WAITING_FOR_KEY_REFRESH.equals(message.outboxState)
                || MessageOutboxEntity.FAILED.equals(message.outboxState))) {
            String deliveryState = MessageOutboxEntity.WAITING_FOR_KEY_REFRESH.equals(message.outboxState)
                    ? "Khóa đã thay đổi · chọn nội dung để gửi lại"
                    : "Chưa gửi · chạm để thử lại";
            TextView delivery = Ui.muted(this, deliveryState);
            delivery.setTextSize(12);
            if (MessageOutboxEntity.WAITING_FOR_KEY_REFRESH.equals(message.outboxState)) {
                if (payload instanceof TextView textBubble) textBubble.setTextIsSelectable(true);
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
            outer.addView(avatar, avatarParams);
            outer.addView(content, contentParams);
        }
        outer.setTag(message.wire.sequenceNumber);
        if (message.pending && MessageOutboxEntity.FAILED.equals(message.outboxState)) {
            outer.setOnClickListener(view -> retryPendingMessage(message.wire.clientMessageId));
            outer.setContentDescription("Tin nhắn chưa gửi. Chạm để thử lại.");
        }
        if (video) {
            bubble.setOnClickListener(view -> viewVideoAttachment(message.wire, attachment));
            bubble.setContentDescription(payload.getContentDescription());
        } else if (image) {
            if (!payload.isClickable()) payload.setOnClickListener(view -> viewImageAttachment(message, attachment));
        } else if (attachment != null) {
            bubble.setOnClickListener(view -> downloadAttachment(attachment));
            bubble.setContentDescription("Tải tệp " + attachment.name() + ", "
                    + formatAttachmentSize(attachment.originalSize()));
        }
        if (conversation != null && !recalled && !message.pending && (!message.decryptionFailed || (canReact && own))) {
            View anchor = bubble;
            View.OnLongClickListener openActions = ignored -> {
                if (selectedConversation == null || !conversation.id.equals(selectedConversation.id)
                        || isMessageRecalled(message.wire)) return false;
                showMessageActions(anchor, conversation, message, attachment);
                return true;
            };
            bubble.setOnLongClickListener(openActions);
            if (payload.isClickable()) payload.setOnLongClickListener(openActions);
            if (quotedMessageCard != null) quotedMessageCard.setOnLongClickListener(openActions);
        }
        outlineReplyTarget(message.wire, media ? payload : bubble);
    }

    private LinearLayout.LayoutParams overlayReactionParams(LinearLayout footer, int anchorWidth, int availableWidth) {
        footer.measure(View.MeasureSpec.makeMeasureSpec(Math.max(anchorWidth, availableWidth), View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(footer.getMeasuredWidth(),
                ViewGroup.LayoutParams.WRAP_CONTENT);
        params.gravity = Gravity.RIGHT;
        // Let the footer extend left without contributing extra width to the message.
        params.leftMargin = Math.min(0, anchorWidth - params.width);
        params.topMargin = -footer.getMeasuredHeight() / 2;
        return params;
    }

    private TextView addMessageTime(LinearLayout bubble, String text, boolean outgoing, boolean asBadge) {
        TextView time = asBadge ? compactMessageBadge(text) : Ui.muted(this, text);
        if (!asBadge) {
            time.setTextSize(12);
            if (outgoing) time.setTextColor(0xFFE1F5EA);
        }
        LinearLayout.LayoutParams params = Ui.wrap();
        params.gravity = Gravity.LEFT;
        params.topMargin = Ui.dp(this, 4);
        bubble.addView(time, params);
        return time;
    }

    private View callHistoryCard(Models.CallHistory history, boolean outgoing, int maxWidth) {
        LinearLayout card = Ui.column(this, 5);
        card.setBackgroundResource(outgoing ? R.drawable.bg_message_self : R.drawable.bg_message_other);
        card.setMinimumWidth(Math.min(maxWidth, Ui.dp(this, 190)));
        int foreground = outgoing ? Color.WHITE : getColor(R.color.ink);
        int secondary = outgoing ? 0xFFE1F5EA : getColor(R.color.muted_ink);

        TextView title = Ui.body(this, callHistoryTitle(history, outgoing));
        title.setTextSize(16);
        title.setMaxWidth(maxWidth - Ui.dp(this, 32));
        title.setTextColor(foreground);
        title.setTypeface(title.getTypeface(), android.graphics.Typeface.BOLD);
        card.addView(title, Ui.wrap());

        LinearLayout detailRow = Ui.row(this, 6);
        detailRow.setGravity(Gravity.CENTER_VERTICAL);
        ImageView icon = new ImageView(this);
        icon.setImageResource(history.media() == Models.CallMedia.VIDEO ? R.drawable.ic_call_video : R.drawable.ic_call_voice);
        icon.setColorFilter(secondary);
        icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        int iconSize = Ui.dp(this, 16);
        detailRow.addView(icon, new LinearLayout.LayoutParams(iconSize, iconSize));
        TextView detail = Ui.body(this, callHistoryDetail(history, outgoing));
        detail.setTextSize(16);
        detail.setTextColor(secondary);
        detail.setMaxWidth(maxWidth - Ui.dp(this, 56));
        LinearLayout.LayoutParams detailParams = Ui.wrap();
        detailParams.setMarginStart(Math.round(detail.getPaint().measureText(" ")));
        detailRow.addView(detail, detailParams);
        card.addView(detailRow, Ui.marginTop(this, Ui.wrap(), 4));

        if (selectedConversation != null && "DIRECT".equals(selectedConversation.type) && !conversationHistoryContextMode) {
            View separator = new View(this);
            separator.setBackgroundColor(outgoing ? 0x55FFFFFF : getColor(R.color.chat_divider));
            LinearLayout.LayoutParams separatorParams = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 1));
            card.addView(separator, Ui.marginTop(this, separatorParams, 4));
            Button redial = new Button(this, null, android.R.attr.borderlessButtonStyle);
            redial.setText("Gọi lại");
            redial.setTextSize(16);
            redial.setAllCaps(false);
            redial.setTextColor(outgoing ? Color.WHITE : getColor(R.color.primary_dark));
            redial.setGravity(Gravity.CENTER);
            redial.setPadding(0, 0, 0, 0);
            int redialMinHeight = Ui.dp(this, 48);
            redial.setMinHeight(redialMinHeight);
            redial.setMinimumHeight(redialMinHeight);
            redial.setOnClickListener(view -> beginDirectCall(history.media()));
            card.addView(redial, Ui.matchWidthWrap());
            card.setPadding(card.getPaddingLeft(), card.getPaddingTop(), card.getPaddingRight(), 0);
        }
        return card;
    }

    private static String callHistoryTitle(Models.CallHistory history, boolean outgoing) {
        return (history.media() == Models.CallMedia.VIDEO ? "Cuộc gọi video" : "Cuộc gọi thoại")
                + (outgoing ? " đi" : " đến");
    }

    private static String callHistoryDetail(Models.CallHistory history, boolean outgoing) {
        return switch (history.outcome()) {
            case CANCELLED -> outgoing ? "Bạn đã huỷ" : "Người gọi đã huỷ";
            case DECLINED -> outgoing ? "Người nhận từ chối" : "Bạn đã từ chối";
            case MISSED -> "Không phản hồi";
            case FAILED -> "Không kết nối được";
            case BUSY -> "Người nhận bận";
            case COMPLETED -> {
                int seconds = history.durationSeconds();
                String minutesAndSeconds = (seconds / 60 % 60) + " phút " + seconds % 60 + " giây";
                if (seconds >= 3600) yield seconds / 3600 + " giờ " + minutesAndSeconds;
                yield seconds >= 60 ? minutesAndSeconds : seconds + " giây";
            }
        };
    }

    private void showMessageActions(View anchor, Models.Conversation conversation, DecryptedMessage message,
            Models.AttachmentReference attachment) {
        if (messageActionsDialog != null && messageActionsDialog.isShowing()) messageActionsDialog.dismiss();
        if (conversationMessageInput != null) hideSoftKeyboard(conversationMessageInput);
        boolean writable = !isClosedGroup(conversation);
        boolean readable = !message.decryptionFailed;
        MessageActionsDialog.SaveOption saveOption = null;
        if (readable && attachment != null) {
            String label = isVideoAttachment(attachment) ? "Lưu video" : isImageAttachment(attachment) ? "Lưu ảnh" : null;
            if (label != null) {
                Consumer<Runnable> save = attachmentDownloadAction(conversation, message.wire, attachment);
                saveOption = new MessageActionsDialog.SaveOption(label, () -> save.accept(() -> { }));
            }
        }
        messageActionsTarget = message.wire.id;
        messageActionsDialog = MessageActionsDialog.show(this, anchor, displayMessageText(message),
                ownReaction(message.wire.id),
                writable && readable ? code -> addMessageReaction(conversation, message.wire.id, code) : null,
                writable && readable ? () -> beginReply(conversation, message) : null,
                canForwardMessage(message, attachment) ? () -> chooseForwardDestination(conversation, message) : null,
                saveOption,
                writable && isOwnMessage(message.wire) ? () -> confirmMessageRecall(conversation, message) : null);
    }

    private void confirmMessageRecall(Models.Conversation conversation, DecryptedMessage message) {
        if (isMessageRecalled(message.wire) || !requireNetworkForAction()) return;
        new AlertDialog.Builder(this)
                .setTitle("Thu hồi tin nhắn")
                .setMessage("Tin nhắn sẽ được thu hồi với mọi người trong cuộc trò chuyện.")
                .setNegativeButton("Hủy", null)
                .setPositiveButton("Thu hồi", (dialog, which) -> recallMessage(conversation, message))
                .show();
    }

    private void recallMessage(Models.Conversation conversation, DecryptedMessage message) {
        Session recallingSession = session;
        UUID id = message.wire.id;
        if (!isCurrentMessageView(conversation, conversationViewGeneration, recallingSession) || isMessageRecalled(message.wire)
                || !isOwnMessage(message.wire) || !requireNetworkForAction() || !pendingMessageRecalls.add(id)) return;
        chatRepository.recallMessage(recallingSession.userId().toString(), conversation.id, id, new ChatRepository.Callback<>() {
            @Override public void onSuccess(Void ignored) {
                if (!isChatSessionCurrent(recallingSession)) return;
                pendingMessageRecalls.remove(id);
                showToast("Đã thu hồi tin nhắn.");
            }
            @Override public void onFailure(Exception failure) {
                if (!isChatSessionCurrent(recallingSession)) return;
                pendingMessageRecalls.remove(id);
                if (failure instanceof ApiClient.ApiFailure apiFailure) {
                    showFailureToast(apiFailure, "Không thể thu hồi tin nhắn. Hãy thử lại.");
                    handleAuthFailure(apiFailure);
                } else {
                    showToast("Không thể cập nhật tin nhắn. Hãy thử lại.");
                }
            }
        });
    }

    private void beginReply(Models.Conversation conversation, DecryptedMessage message) {
        if (isMessageRecalled(message.wire)) return;
        MessageContext.ReplyTarget target = message.wire.sequenceNumber > 0
                ? new MessageContext.ReplyTarget(message.wire.id, message.wire.sequenceNumber) : null;
        setReplyContext(MessageContext.reply(messageAuthorName(conversation, message), displayMessageText(message), target));
        replyTargetMessageId = message.wire.id;
        closeConversationEmojiPicker();
        if (conversationMessageInput != null) Ui.requestSoftKeyboard(this, conversationMessageInput);
    }

    private String messageAuthorName(Models.Conversation conversation, DecryptedMessage message) {
        String author = messageSenderName(message, conversation);
        if (session != null && isOwnMessage(message.wire)) {
            String knownName = conversation.memberDisplayNames.get(session.userId());
            author = knownName == null || knownName.isBlank() ? avatarNameForMessage(message, author) : knownName;
        }
        return author;
    }

    private void openQuotedMessage(Models.Conversation conversation, DecryptedMessage reply, MessageContext.Quote quote) {
        if (selectedConversation == null || !selectedConversation.id.equals(conversation.id)
                || conversationTimelineView == null || isMessageRecalled(reply.wire)) return;
        clearReplyJump();
        MessageContext.ReplyTarget target = quote.target() == null ? findLegacyReplyTarget(conversation, reply, quote) : quote.target();
        if (target == null || target.messageId().equals(reply.wire.id)
                || (reply.wire.sequenceNumber > 0 && target.sequenceNumber() >= reply.wire.sequenceNumber)) {
            showToast("Không xác định được tin nhắn gốc.");
            return;
        }
        hideSoftKeyboard(conversationMessageInput);
        ReplyJump jump = new ReplyJump(target);
        replyJump = jump;
        if (conversationMessages.stream().anyMatch(message -> target.matches(message.wire))) {
            jump.scrollOnRender = true;
            renderConversationTimeline();
            return;
        }
        String accountId = currentAccountId();
        if (accountId == null) {
            showMissingReplyTarget(jump);
            return;
        }
        int generation = conversationViewGeneration;
        chatRepository.loadMessageContext(accountId, conversation.id, target.sequenceNumber(), new ChatRepository.Callback<>() {
            @Override public void onSuccess(List<Models.WireMessage> messages) {
                if (!isCurrentReplyJump(conversation, generation, jump)) return;
                if (messages != null && messages.stream().anyMatch(target::matches)) {
                    showReplyHistoryContext(conversation, jump, messages);
                } else loadReplyTargetFromServer(conversation, generation, jump);
            }

            @Override public void onFailure(Exception failure) {
                if (isCurrentReplyJump(conversation, generation, jump)) loadReplyTargetFromServer(conversation, generation, jump);
            }
        });
    }

    private MessageContext.ReplyTarget findLegacyReplyTarget(Models.Conversation conversation, DecryptedMessage reply,
            MessageContext.Quote quote) {
        MessageContext.ReplyTarget target = null;
        for (DecryptedMessage candidate : conversationMessages) {
            long sequence = candidate.wire.sequenceNumber;
            if (candidate.pending || candidate.decryptionFailed || candidate.wire.callHistory != null || sequence < 1
                    || candidate.wire.id.equals(reply.wire.id) || isMessageRecalled(candidate.wire)
                    || (reply.wire.sequenceNumber > 0 && sequence >= reply.wire.sequenceNumber)) continue;
            MessageContext.Quote candidateQuote = MessageContext.reply(
                    messageAuthorName(conversation, candidate), displayMessageText(candidate)).quote();
            if (!quote.equals(candidateQuote)) continue;
            if (target != null) return null;
            target = new MessageContext.ReplyTarget(candidate.wire.id, sequence);
        }
        return target;
    }

    private void loadReplyTargetFromServer(Models.Conversation conversation, int generation, ReplyJump jump) {
        if (!networkAvailable || jump.target.sequenceNumber() == Long.MAX_VALUE) {
            showMissingReplyTarget(jump);
            return;
        }
        // A jump reads one window without marking the intervening history as synced.
        api.messagesBefore(conversation.id, jump.target.sequenceNumber() + 1, ChatRepository.HISTORY_PAGE_SIZE,
                new ApiClient.Callback<>() {
                    @Override public void onSuccess(List<Models.WireMessage> messages) {
                        if (!isCurrentReplyJump(conversation, generation, jump)) return;
                        if (messages != null && messages.stream().anyMatch(jump.target::matches)) {
                            showReplyHistoryContext(conversation, jump, messages);
                        } else showMissingReplyTarget(jump);
                    }

                    @Override public void onFailure(ApiClient.ApiFailure failure) {
                        if (!isCurrentReplyJump(conversation, generation, jump)) return;
                        if (failure.requiresSignIn() || failure.httpStatus() == 403 || failure.httpStatus() == 404) {
                            clearReplyJump();
                            handleConversationAccessFailure(failure);
                        } else showMissingReplyTarget(jump);
                    }
                });
    }

    private boolean isCurrentReplyJump(Models.Conversation conversation, int generation, ReplyJump jump) {
        return jump == replyJump && generation == conversationViewGeneration && conversationTimelineView != null
                && selectedConversation != null && selectedConversation.id.equals(conversation.id);
    }

    private void showReplyHistoryContext(Models.Conversation conversation, ReplyJump jump, List<Models.WireMessage> messages) {
        int generation = enterConversationHistoryContext();
        jump.scrollOnRender = true;
        ensureHistoryKeys(conversation, false, List.copyOf(messages), 0, new LinkedHashMap<>(), generation);
    }

    private void showMissingReplyTarget(ReplyJump jump) {
        if (jump != replyJump) return;
        clearReplyJump();
        showToast("Không tìm thấy tin nhắn gốc.");
    }

    private void outlineReplyTarget(Models.WireMessage message, View surface) {
        if (replyJump == null || !replyJump.target.matches(message)) return;
        GradientDrawable outline = new GradientDrawable();
        outline.setColor(Color.TRANSPARENT);
        outline.setCornerRadius(Ui.dp(this, 12));
        outline.setStroke(Ui.dp(this, 2), getColor(R.color.chat_reply_highlight));
        replyJump.originalForegrounds.put(surface, surface.getForeground());
        surface.setForeground(outline);
    }

    private void clearReplyJump() {
        if (replyJump == null) return;
        replyJump.originalForegrounds.forEach(View::setForeground);
        replyJump = null;
    }

    private void setReplyContext(MessageContext context) {
        replyContext = context;
        if (context == null) replyTargetMessageId = null;
        if (replyPreview == null) return;
        replyPreview.removeAllViews();
        replyPreview.setVisibility(context == null ? View.GONE : View.VISIBLE);
        if (context == null) return;
        View preview = quoteCard(context.quote(), false, getResources().getDisplayMetrics().widthPixels - Ui.dp(this, 86));
        preview.setContentDescription("Đang phản hồi " + context.quote().author() + ". " + context.quote().excerpt());
        replyPreview.addView(preview, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        TextView cancel = Ui.body(this, "×");
        cancel.setTextSize(26);
        cancel.setGravity(Gravity.CENTER);
        cancel.setContentDescription("Hủy phản hồi");
        cancel.setOnClickListener(view -> setReplyContext(null));
        replyPreview.addView(cancel, new LinearLayout.LayoutParams(Ui.dp(this, 44), Ui.dp(this, 44)));
    }

    private View quoteCard(MessageContext.Quote quote, boolean own, int maxWidth) {
        LinearLayout card = Ui.column(this, 3);
        int horizontal = Ui.dp(this, 10);
        card.setPadding(horizontal, Ui.dp(this, 7), horizontal, Ui.dp(this, 7));
        GradientDrawable background = new GradientDrawable();
        background.setCornerRadius(Ui.dp(this, 8));
        background.setColor(own ? Color.argb(70, 0, 0, 0) : getColor(R.color.primary_soft));
        card.setBackground(background);

        TextView author = Ui.body(this, quote.author());
        author.setTextColor(own ? Color.WHITE : getColor(R.color.primary_dark));
        author.setTypeface(author.getTypeface(), android.graphics.Typeface.BOLD);
        author.setTextSize(13);
        author.setSingleLine(true);
        author.setEllipsize(android.text.TextUtils.TruncateAt.END);
        author.setMaxWidth(Math.max(1, maxWidth - 2 * horizontal));
        TextView excerpt = Ui.muted(this, quote.excerpt());
        excerpt.setTextColor(own ? Color.argb(225, 255, 255, 255) : getColor(R.color.muted_ink));
        excerpt.setTextSize(13);
        excerpt.setMaxLines(3);
        excerpt.setEllipsize(android.text.TextUtils.TruncateAt.END);
        excerpt.setMaxWidth(Math.max(1, maxWidth - 2 * horizontal));
        card.addView(author, Ui.wrap());
        card.addView(excerpt, Ui.wrap());
        return card;
    }

    private void addQuickReaction(LinearLayout footer, UUID messageId, IntConsumer onReaction) {
        int ownCode = ownReaction(messageId);
        MessageActionsDialog.Reaction reaction = ownCode > 0
                ? MessageActionsDialog.Reaction.values()[ownCode - 1] : MessageActionsDialog.Reaction.HEART;
        TextView button = Ui.body(this, ownCode == 0 ? "♡" : reaction.emoji);
        button.setGravity(Gravity.CENTER);
        button.setTextSize(REACTION_TEXT_SIZE_SP);
        button.setTextColor(getColor(R.color.primary_dark));
        button.setContentDescription(reaction == MessageActionsDialog.Reaction.HEART ? "Thả tim cho tin nhắn"
                : "Thả cảm xúc " + reaction.label + " cho tin nhắn");
        int size = Ui.dp(this, QUICK_REACTION_SIZE_DP);
        int diameter = Math.min(size, Math.max(Ui.dp(this, QUICK_REACTION_CIRCLE_SIZE_DP),
                button.getLineHeight() + Ui.dp(this, 4)));
        int inset = (size - diameter) / 2;
        int oppositeInset = size - diameter - inset;
        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        circle.setColor(getColor(R.color.surface));
        circle.setStroke(Ui.dp(this, 1), getColor(R.color.chat_divider));
        button.setBackground(new InsetDrawable(circle, inset, inset, oppositeInset, oppositeInset));
        button.setOnClickListener(view -> onReaction.accept(reaction.code));
        LinearLayout.LayoutParams buttonParams = new LinearLayout.LayoutParams(size, size);
        if (footer.getChildCount() > 0) buttonParams.leftMargin = Ui.dp(this, 4) - inset;
        footer.addView(button, buttonParams);
    }

    private TextView addReactionSummary(LinearLayout footer, UUID messageId) {
        Map<ReactionSlot, MessageReactionClient.Reaction> reactions = messageReactions.get(messageId);
        if (reactions == null || reactions.isEmpty()) return null;
        MessageActionsDialog.Reaction[] options = MessageActionsDialog.Reaction.values();
        int[] counts = new int[options.length + 1];
        int total = 0;
        for (MessageReactionClient.Reaction reaction : reactions.values()) {
            if (reaction.code() == 0) continue;
            counts[reaction.code()]++;
            total++;
        }
        if (total == 0) return null;
        List<MessageActionsDialog.Reaction> ranked = new ArrayList<>(List.of(options));
        ranked.removeIf(reaction -> counts[reaction.code] == 0);
        ranked.sort((first, second) -> Integer.compare(counts[second.code], counts[first.code]));
        List<String> emojis = new ArrayList<>(2);
        List<String> labels = new ArrayList<>(2);
        for (MessageActionsDialog.Reaction reaction : ranked.subList(0, Math.min(2, ranked.size()))) {
            emojis.add(reaction.emoji);
            labels.add(reaction.label + " " + counts[reaction.code]);
        }
        TextView badge = Ui.body(this, String.join(" ", emojis) + "  " + total);
        badge.setTextSize(REACTION_TEXT_SIZE_SP);
        badge.setSingleLine(true);
        badge.setEllipsize(android.text.TextUtils.TruncateAt.END);
        badge.setPadding(Ui.dp(this, 7), Ui.dp(this, 2), Ui.dp(this, 7), Ui.dp(this, 2));
        badge.setContentDescription(total + " lượt cảm xúc. " + String.join(", ", labels));
        GradientDrawable background = new GradientDrawable();
        background.setCornerRadius(Ui.dp(this, 14));
        background.setColor(getColor(R.color.surface));
        background.setStroke(Ui.dp(this, 1), getColor(R.color.chat_divider));
        badge.setBackground(background);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        footer.addView(badge, params);
        return badge;
    }

    private int ownReaction(UUID messageId) {
        Map<ReactionSlot, MessageReactionClient.Reaction> reactions = messageReactions.get(messageId);
        if (reactions == null || session == null) return 0;
        MessageReactionClient.Reaction latest = null;
        for (MessageReactionClient.Reaction reaction : reactions.values()) {
            if (reaction.code() != 0 && session.userId().equals(reaction.userId())
                    && (latest == null || reaction.revision() > latest.revision())) latest = reaction;
        }
        return latest == null ? 0 : latest.code();
    }

    private void refreshConversationReactions() {
        if (selectedConversation == null || conversationTimelineView == null) return;
        requestMessageReactions(messageIds(conversationMessages), true);
    }

    private static List<UUID> messageIds(List<DecryptedMessage> messages) {
        List<UUID> ids = new ArrayList<>(messages.size());
        for (DecryptedMessage message : messages) {
            if (!message.wire.isRecalled() && message.wire.callHistory == null) ids.add(message.wire.id);
        }
        return ids;
    }

    private void requestMessageReactions(List<UUID> messageIds, boolean refresh) {
        Models.Conversation conversation = selectedConversation;
        Session readingSession = session;
        var readingIdentity = identity;
        if (!networkAvailable || conversation == null || readingSession == null || readingIdentity == null
                || messageIds.isEmpty()) return;
        int generation = conversationViewGeneration;
        List<UUID> requested = new ArrayList<>();
        for (UUID id : messageIds) {
            if (recalledMessages.containsKey(id)) continue;
            Boolean read = messageReactionReads.get(id);
            if (Boolean.FALSE.equals(read)) {
                if (refresh) pendingReactionRefreshes.add(id);
                continue;
            }
            if (!refresh && Boolean.TRUE.equals(read)) continue;
            messageReactionReads.put(id, false);
            requested.add(id);
        }
        final int pageSize = 40;
        for (int i = 0; i < requested.size(); i += pageSize) {
            List<UUID> page = requested.subList(i, Math.min(i + pageSize, requested.size()));
            messageReactionClient.load(conversation.id, page, readingSession, readingIdentity, new ApiClient.Callback<>() {
                @Override public void onSuccess(List<MessageReactionClient.Reaction> reactions) {
                    if (!isCurrentMessageView(conversation, generation, readingSession)) return;
                    List<UUID> refreshAgain = new ArrayList<>();
                    for (UUID id : page) {
                        messageReactionReads.put(id, true);
                        if (pendingReactionRefreshes.remove(id)) refreshAgain.add(id);
                    }
                    mergeMessageReactions(reactions);
                    if (!refreshAgain.isEmpty()) requestMessageReactions(refreshAgain, true);
                }
                @Override public void onFailure(ApiClient.ApiFailure failure) {
                    if (!isCurrentMessageView(conversation, generation, readingSession)) return;
                    for (UUID id : page) {
                        messageReactionReads.remove(id, false);
                        pendingReactionRefreshes.remove(id);
                    }
                }
            });
        }
    }

    private void mergeMessageReactions(List<MessageReactionClient.Reaction> reactions) {
        boolean changed = false;
        for (MessageReactionClient.Reaction reaction : reactions) {
            if (recalledMessages.containsKey(reaction.messageId())) continue;
            Map<ReactionSlot, MessageReactionClient.Reaction> authors =
                    messageReactions.computeIfAbsent(reaction.messageId(), ignored -> new LinkedHashMap<>());
            ReactionSlot slot = new ReactionSlot(reaction.userId(), reaction.additive() ? reaction.operationId() : null);
            MessageReactionClient.Reaction previous = authors.get(slot);
            if (previous != null && previous.revision() >= reaction.revision()) continue;
            authors.put(slot, reaction);
            changed = true;
        }
        if (changed && !conversationSearchActive) renderConversationTimeline();
    }

    private boolean isCurrentMessageView(Models.Conversation conversation, int generation, Session operationSession) {
        return generation == conversationViewGeneration && selectedConversation != null
                && conversation.id.equals(selectedConversation.id) && isChatSessionCurrent(operationSession);
    }

    private boolean isChatSessionCurrent(Session operationSession) {
        return session != null && operationSession != null && operationSession.userId().equals(session.userId())
                && operationSession.deviceId().equals(session.deviceId()) && !isFinishing() && !isDestroyed();
    }

    private void addMessageReaction(Models.Conversation conversation, UUID messageId, int code) {
        Session sendingSession = session;
        var sendingIdentity = identity;
        if (!isCurrentMessageView(conversation, conversationViewGeneration, sendingSession)
                || recalledMessages.containsKey(messageId) || sendingIdentity == null
                || isClosedGroup(selectedConversation) || !requireNetworkForAction()) return;
        ArrayDeque<Integer> queue = pendingMessageReactions.computeIfAbsent(messageId, ignored -> new ArrayDeque<>());
        queue.addLast(code);
        if (queue.size() == 1) sendMessageReaction(conversation, messageId, queue, sendingSession, sendingIdentity);
    }

    private void sendMessageReaction(Models.Conversation conversation, UUID messageId, ArrayDeque<Integer> queue,
            Session sendingSession, DeviceIdentityManager.DeviceIdentity sendingIdentity) {
        if (!isChatSessionCurrent(sendingSession)) {
            pendingMessageReactions.remove(messageId, queue);
            return;
        }
        messageReactionClient.append(conversation, messageId, queue.getFirst(), sendingSession, sendingIdentity,
                new ApiClient.Callback<>() {
                    @Override public void onSuccess(MessageReactionClient.Reaction reaction) {
                        if (pendingMessageReactions.get(messageId) != queue) return;
                        queue.removeFirst();
                        if (isCurrentMessageView(conversation, conversationViewGeneration, sendingSession)) {
                            mergeMessageReactions(List.of(reaction));
                        }
                        if (queue.isEmpty()) {
                            pendingMessageReactions.remove(messageId, queue);
                        } else {
                            sendMessageReaction(conversation, messageId, queue, sendingSession, sendingIdentity);
                        }
                    }

                    @Override public void onFailure(ApiClient.ApiFailure failure) {
                        if (!pendingMessageReactions.remove(messageId, queue) || !isChatSessionCurrent(sendingSession)) return;
                        showFailureToast(failure, "Không thể lưu cảm xúc. Hãy thử lại.");
                        handleAuthFailure(failure);
                        if (isCurrentMessageView(conversation, conversationViewGeneration, sendingSession)) {
                            requestMessageReactions(List.of(messageId), true);
                        }
                    }
                });
    }

    private record ForwardDestination(String label, Models.Conversation conversation, Models.Friend friend) {}
    private record ForwardPickerRow(String heading, ForwardDestination destination) {}

    private boolean canForwardMessage(DecryptedMessage message, Models.AttachmentReference attachment) {
        if (message.decryptionFailed) return false;
        if (!"ATTACHMENT".equals(message.wire.packetKind)) return true;
        return attachment != null && !isImageAttachment(attachment) && !isVideoAttachment(attachment);
    }

    private void chooseForwardDestination(Models.Conversation source, DecryptedMessage message) {
        Models.AttachmentReference attachment = "ATTACHMENT".equals(message.wire.packetKind)
                ? attachmentMeta(message.plaintext, message.wire) : null;
        if (isMessageRecalled(message.wire) || !canForwardMessage(message, attachment)) return;
        Session sendingSession = session;
        var sendingIdentity = identity;
        if (!isChatSessionCurrent(sendingSession) || sendingIdentity == null || !requireNetworkForAction()) return;
        int generation = conversationViewGeneration;
        String accountId = sendingSession.userId().toString();
        setChatStatus("Đang tải người nhận…");
        api.conversations(accountId, new ApiClient.Callback<>() {
            @Override public void onSuccess(List<Models.Conversation> conversations) {
                if (!isCurrentMessageView(source, generation, sendingSession)) return;
                api.friends(accountId, new ApiClient.Callback<>() {
                    @Override public void onSuccess(List<Models.Friend> friends) {
                        if (!isCurrentMessageView(source, generation, sendingSession)) return;
                        setChatStatus("");
                        List<ForwardDestination> destinations = forwardDestinations(source, conversations, friends);
                        showForwardDestinations(source, message, destinations, generation, sendingSession, sendingIdentity);
                    }
                    @Override public void onFailure(ApiClient.ApiFailure failure) {
                        if (isCurrentMessageView(source, generation, sendingSession)) {
                            showForwardFailure(source, sendingSession, failure);
                        }
                    }
                });
            }
            @Override public void onFailure(ApiClient.ApiFailure failure) {
                if (isCurrentMessageView(source, generation, sendingSession)) {
                    showForwardFailure(source, sendingSession, failure);
                }
            }
        });
    }

    private List<ForwardDestination> forwardDestinations(Models.Conversation source,
            List<Models.Conversation> conversations, List<Models.Friend> friends) {
        Map<UUID, Models.Conversation> directChats = new LinkedHashMap<>();
        List<ForwardDestination> destinations = new ArrayList<>();
        UUID sourcePeer = "DIRECT".equals(source.type) ? directConversationPeer(source) : null;
        for (Models.Conversation conversation : conversations) {
            if (conversation.id.equals(source.id) || !"ACTIVE".equals(conversation.status)) continue;
            if (isActiveGroupMember(conversation)) {
                destinations.add(new ForwardDestination(conversationRowTitle(conversation) + " · Nhóm", conversation, null));
            } else if ("DIRECT".equals(conversation.type)) {
                UUID peer = directConversationPeer(conversation);
                if (peer != null) directChats.put(peer, conversation);
            }
        }
        for (Models.Friend friend : acceptedFriends(friends)) {
            if (!friend.userId.equals(sourcePeer)) {
                destinations.add(new ForwardDestination(groupMemberDisplayName(friend), directChats.get(friend.userId), friend));
            }
        }
        destinations.sort(java.util.Comparator.comparing(ForwardDestination::label, String.CASE_INSENSITIVE_ORDER));
        return destinations;
    }

    private void showForwardDestinations(Models.Conversation source, DecryptedMessage message,
            List<ForwardDestination> destinations, int generation, Session sendingSession,
            DeviceIdentityManager.DeviceIdentity sendingIdentity) {
        String preview = displayMessageText(message);
        if ("ATTACHMENT".equals(message.wire.packetKind)) {
            Models.AttachmentReference attachment = attachmentMeta(message.plaintext, message.wire);
            if (attachment == null) preview = "Tệp đính kèm";
            else {
                String type = isVideoAttachment(attachment) ? "Video" : isImageAttachment(attachment) ? "Ảnh" : "Tệp";
                preview = type + " · " + attachment.name();
            }
        }
        showForwardPicker(destinations, preview, selected -> {
            if (!isCurrentMessageView(source, generation, sendingSession)) return true;
            if (isMessageRecalled(message.wire)) {
                showToast(MESSAGE_RECALLED_TEXT);
                return true;
            }
            if (!requireNetworkForAction()) return false;
            new ForwardBatch(source, message, selected, sendingSession, sendingIdentity).sendNext();
            return true;
        });
    }

    private Dialog showForwardPicker(List<ForwardDestination> destinations, String messagePreview,
            Predicate<List<ForwardDestination>> submit) {
        if (forwardPickerDialog != null) forwardPickerDialog.dismiss();
        Dialog dialog = new Dialog(this);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setTitle("Chuyển tiếp");
        dialog.setCanceledOnTouchOutside(false);

        int pickerBackground = 0xFFF5F5F5;
        LinearLayout page = Ui.column(this, 0);
        page.setBackgroundColor(pickerBackground);
        page.setFocusableInTouchMode(true);
        LinearLayout header = Ui.row(this, 0);
        header.setBackgroundResource(R.drawable.bg_chat_toolbar);
        header.setPadding(Ui.dp(this, 8), Ui.dp(this, 8), Ui.dp(this, 16), Ui.dp(this, 8));
        ImageButton back = new ImageButton(this);
        back.setImageResource(R.drawable.ic_arrow_back);
        back.setColorFilter(Color.WHITE);
        back.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        back.setBackgroundColor(Color.TRANSPARENT);
        back.setContentDescription("Quay lại");
        back.setOnClickListener(view -> dialog.dismiss());
        header.addView(back, new LinearLayout.LayoutParams(Ui.dp(this, 48), Ui.dp(this, 48)));
        LinearLayout heading = Ui.column(this, 0);
        TextView title = Ui.titleSmall(this, "Chuyển tiếp");
        title.setTextSize(20);
        title.setTextColor(Color.WHITE);
        heading.addView(title, Ui.matchWidthWrap());
        TextView selectionCount = Ui.muted(this, "Đã chọn 0");
        selectionCount.setTextColor(0xFFE1F5EA);
        selectionCount.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        heading.addView(selectionCount, Ui.matchWidthWrap());
        header.addView(heading, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        page.addView(header, Ui.matchWidthWrap());

        EditText search = Ui.input(this, "Tìm bạn bè hoặc nhóm", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_FILTER);
        search.setSingleLine(true);
        search.setMinHeight(Ui.dp(this, 48));
        search.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        search.setBackgroundResource(R.drawable.bg_group_member_panel);
        search.setBackgroundTintList(null);
        android.graphics.drawable.Drawable searchIcon = getDrawable(R.drawable.ic_search).mutate();
        searchIcon.setTint(getColor(R.color.muted_ink));
        int iconSize = Ui.dp(this, 24);
        searchIcon.setBounds(0, 0, iconSize, iconSize);
        search.setCompoundDrawablesRelative(searchIcon, null, null, null);
        search.setCompoundDrawablePadding(Ui.dp(this, 8));
        search.setOnEditorActionListener((view, actionId, event) -> {
            if (actionId != EditorInfo.IME_ACTION_SEARCH) return false;
            hideSoftKeyboard(search);
            return true;
        });
        LinearLayout searchArea = Ui.column(this, 0);
        searchArea.setBackgroundColor(getColor(R.color.surface));
        LinearLayout.LayoutParams searchParams = Ui.matchWidthWrap();
        searchParams.setMargins(Ui.dp(this, 16), Ui.dp(this, 12), Ui.dp(this, 16), Ui.dp(this, 12));
        searchArea.addView(search, searchParams);

        View searchDivider = new View(this);
        searchDivider.setBackgroundColor(getColor(R.color.chat_divider));
        searchArea.addView(searchDivider, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 1)));
        page.addView(searchArea, Ui.matchWidthWrap());

        FrameLayout listArea = new FrameLayout(this);
        ListView list = new ListView(this);
        list.setBackgroundColor(pickerBackground);
        list.setDivider(null);
        list.setItemsCanFocus(true);
        listArea.addView(list, Ui.match());
        TextView empty = Ui.muted(this, "Chưa có bạn bè hoặc nhóm để chuyển tiếp.");
        empty.setGravity(Gravity.CENTER);
        empty.setPadding(Ui.dp(this, 16), Ui.dp(this, 16), Ui.dp(this, 16), Ui.dp(this, 16));
        listArea.addView(empty, Ui.match());
        page.addView(listArea, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        View divider = new View(this);
        divider.setBackgroundColor(getColor(R.color.outline));
        page.addView(divider, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 1)));
        LinearLayout footer = Ui.column(this, 0);
        footer.setBackgroundColor(getColor(R.color.surface));
        footer.setPadding(Ui.dp(this, 16), Ui.dp(this, 12), Ui.dp(this, 16), Ui.dp(this, 12));
        TextView preview = Ui.body(this, messagePreview);
        GradientDrawable previewBackground = new GradientDrawable();
        previewBackground.setColor(0xFFF2F2F2);
        previewBackground.setCornerRadius(Ui.dp(this, 8));
        preview.setBackground(previewBackground);
        preview.setPadding(Ui.dp(this, 12), Ui.dp(this, 8), Ui.dp(this, 12), Ui.dp(this, 8));
        preview.setSingleLine(true);
        preview.setEllipsize(android.text.TextUtils.TruncateAt.END);
        preview.setContentDescription("Tin nhắn chuyển tiếp. " + messagePreview);
        footer.addView(preview, Ui.matchWidthWrap());
        Button send = Ui.primaryButton(this, "Gửi");
        send.setMinHeight(Ui.dp(this, 48));
        footer.addView(send, Ui.marginTop(this, Ui.matchWidthWrap(), 8));
        page.addView(footer, Ui.matchWidthWrap());

        Set<ForwardDestination> selected = new LinkedHashSet<>();
        Map<ForwardDestination, String> searchKeys = new LinkedHashMap<>();
        for (ForwardDestination destination : destinations) {
            Models.Friend friend = destination.friend();
            String handle = friend == null || friend.handle == null ? "" : friend.handle;
            searchKeys.put(destination, forwardSearchKey(destination.label() + " " + handle));
        }
        List<ForwardPickerRow> visible = forwardPickerRows(searchKeys, "");
        Runnable updateSelection = () -> {
            selectionCount.setText("Đã chọn " + selected.size());
            send.setEnabled(!selected.isEmpty());
            send.setAlpha(selected.isEmpty() ? 0.45f : 1f);
        };
        BaseAdapter adapter = new BaseAdapter() {
            @Override public int getCount() { return visible.size(); }
            @Override public ForwardPickerRow getItem(int position) { return visible.get(position); }
            @Override public long getItemId(int position) { return position; }
            @Override public boolean areAllItemsEnabled() { return false; }
            @Override public boolean isEnabled(int position) { return getItem(position).destination() != null; }
            @Override public int getViewTypeCount() { return 2; }
            @Override public int getItemViewType(int position) { return isEnabled(position) ? 0 : 1; }
            @Override public View getView(int position, View convertView, ViewGroup parent) {
                ForwardPickerRow item = getItem(position);
                ForwardDestination destination = item.destination();
                if (destination == null) {
                    TextView sectionTitle = Ui.titleSmall(MainActivity.this, item.heading());
                    sectionTitle.setTypeface(sectionTitle.getTypeface(), android.graphics.Typeface.BOLD);
                    sectionTitle.setBackgroundColor(pickerBackground);
                    sectionTitle.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
                    int inset = Ui.dp(MainActivity.this, 16);
                    int verticalInset = Ui.dp(MainActivity.this, 8);
                    sectionTitle.setPaddingRelative(inset, verticalInset, inset, verticalInset);
                    sectionTitle.setLayoutParams(new android.widget.AbsListView.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                    sectionTitle.setAccessibilityHeading(true);
                    return sectionTitle;
                }
                boolean checked = selected.contains(destination);
                HomeListAvatar avatar = homeListAvatar(destination.label());
                if (destination.friend() != null) {
                    bindPeerAvatar(avatar, destination.friend().userId, destination.label());
                } else {
                    avatar.showResource(GroupAvatarCatalog.drawableFor(destination.conversation().groupAvatarId));
                }
                avatar.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                LinearLayout row = recipientChoiceRow(destination.label(), avatar, checked);
                row.setBackgroundResource(R.drawable.bg_forward_recipient_row);
                row.setActivated(checked);
                row.setContentDescription(destination.label());
                row.setAccessibilityDelegate(new View.AccessibilityDelegate() {
                    @Override public void onInitializeAccessibilityNodeInfo(View host,
                            android.view.accessibility.AccessibilityNodeInfo info) {
                        super.onInitializeAccessibilityNodeInfo(host, info);
                        info.setClassName(android.widget.CheckBox.class.getName());
                        info.setCheckable(true);
                        info.setChecked(host.isActivated());
                    }
                });
                row.setOnClickListener(view -> {
                    if (!selected.add(destination)) selected.remove(destination);
                    updateSelection.run();
                    notifyDataSetChanged();
                });
                return row;
            }
        };
        list.setAdapter(adapter);
        list.setEmptyView(empty);
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence value, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence value, int start, int before, int count) {
                String query = forwardSearchKey(value.toString());
                visible.clear();
                visible.addAll(forwardPickerRows(searchKeys, query));
                empty.setText(query.isEmpty() ? "Chưa có bạn bè hoặc nhóm để chuyển tiếp."
                        : "Không tìm thấy bạn bè hoặc nhóm phù hợp.");
                adapter.notifyDataSetChanged();
                list.setSelection(0);
            }
            @Override public void afterTextChanged(Editable value) { }
        });
        send.setOnClickListener(view -> {
            if (!send.isEnabled() || selected.isEmpty()) return;
            send.setEnabled(false);
            if (submit.test(List.copyOf(selected))) {
                hideSoftKeyboard(search);
                dialog.dismiss();
            } else updateSelection.run();
        });
        updateSelection.run();
        dialog.setContentView(page);
        dialog.setOnDismissListener(ignored -> {
            if (forwardPickerDialog == dialog) forwardPickerDialog = null;
        });
        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(pickerBackground));
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                    | WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        }
        forwardPickerDialog = dialog;
        dialog.show();
        if (window != null) window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        page.requestFocus();
        return dialog;
    }

    private List<ForwardPickerRow> forwardPickerRows(Map<ForwardDestination, String> searchKeys, String query) {
        List<ForwardPickerRow> groups = new ArrayList<>();
        List<ForwardPickerRow> friends = new ArrayList<>();
        for (Map.Entry<ForwardDestination, String> entry : searchKeys.entrySet()) {
            if (!entry.getValue().contains(query)) continue;
            ForwardDestination destination = entry.getKey();
            boolean group = destination.friend() == null;
            List<ForwardPickerRow> section = group ? groups : friends;
            if (section.isEmpty()) section.add(new ForwardPickerRow(group ? "Nhóm" : "Bạn bè", null));
            section.add(new ForwardPickerRow(null, destination));
        }
        groups.addAll(friends);
        return groups;
    }

    private String forwardSearchKey(String text) {
        String lower = text.trim().toLowerCase(Locale.ROOT);
        return Normalizer.normalize(lower, Normalizer.Form.NFD).replaceAll("\\p{M}+", "").replace('đ', 'd');
    }

    private final class ForwardBatch {
        private final Models.Conversation source;
        private final DecryptedMessage message;
        private final List<ForwardDestination> destinations;
        private final Session sendingSession;
        private final DeviceIdentityManager.DeviceIdentity sendingIdentity;
        private int nextDestination;
        private int sentCount;
        private String failedDestination;
        private ApiClient.ApiFailure fingerprintWarning;
        private String progressLabel;

        ForwardBatch(Models.Conversation source, DecryptedMessage message, List<ForwardDestination> destinations,
                Session sendingSession, DeviceIdentityManager.DeviceIdentity sendingIdentity) {
            this.source = source;
            this.message = message;
            this.destinations = destinations;
            this.sendingSession = sendingSession;
            this.sendingIdentity = sendingIdentity;
        }

        private void sendNext() {
            if (!isChatSessionCurrent(sendingSession)) return;
            if (nextDestination == destinations.size()) {
                finish();
                return;
            }
            if (isMessageRecalled(message.wire)) {
                clearProgress();
                showToast(MESSAGE_RECALLED_TEXT);
                return;
            }
            ForwardDestination target = destinations.get(nextDestination++);
            progress("Đang chuẩn bị…");
            if (target.conversation() != null) {
                sendForwardedMessage(this, target.conversation());
                return;
            }
            api.createConversation("DIRECT", null, List.of(target.friend().userId), null, sendingSession.userId().toString(),
                    new ApiClient.Callback<>() {
                        @Override public void onSuccess(Models.Conversation destination) {
                            sendForwardedMessage(ForwardBatch.this, destination);
                        }
                        @Override public void onFailure(ApiClient.ApiFailure failure) { failed(failure); }
                    });
        }

        private void sent() {
            sentCount++;
            mainHandler.post(this::sendNext);
        }

        private void failed(ApiClient.ApiFailure failure) {
            failed(failure, null);
        }

        private void failed(ApiClient.ApiFailure failure, String reason) {
            if (!isChatSessionCurrent(sendingSession)) return;
            if (destinations.size() == 1 || (failure != null && failure.requiresSignIn())) {
                clearProgress();
                if (reason != null) showFailureToast(reason, "Không thể chuyển tiếp. Hãy thử lại.");
                else showForwardFailure(source, sendingSession, failure);
                return;
            }
            failedDestination = destinations.get(nextDestination - 1).label();
            if (failure != null) {
                if ("CHAT_FINGERPRINT_CHANGED".equals(failure.code())) fingerprintWarning = failure;
                handleAuthFailure(failure);
            }
            mainHandler.post(this::sendNext);
        }

        private void progress(String status) {
            if (activityStopped || !isChatSessionCurrent(sendingSession)) return;
            String label = destinations.size() == 1 ? status : nextDestination + "/" + destinations.size() + " · " + status;
            progressLabel = "Chuyển tiếp · " + label;
            visibleForwardBatch = this;
            if (selectedConversation != null && source.id.equals(selectedConversation.id)) setChatStatus("");
        }

        private void clearProgress() {
            if (visibleForwardBatch == this) {
                visibleForwardBatch = null;
                if (selectedConversation != null && source.id.equals(selectedConversation.id)) setChatStatus("");
            }
            if (sentCount > 0 && isChatSessionCurrent(sendingSession)) refreshConversationCache();
        }

        private void finish() {
            clearProgress();
            int failedCount = destinations.size() - sentCount;
            if (failedCount > 0) {
                String recipient = failedCount == 1 ? failedDestination : failedCount + " cuộc trò chuyện";
                showToast("Chưa chuyển tiếp đến " + recipient + ".");
            }
            if (fingerprintWarning != null) showFailureToast(fingerprintWarning);
        }
    }

    private void sendForwardedMessage(ForwardBatch batch, Models.Conversation destination) {
        Session sendingSession = batch.sendingSession;
        DeviceIdentityManager.DeviceIdentity sendingIdentity = batch.sendingIdentity;
        DecryptedMessage message = batch.message;
        if (!isChatSessionCurrent(sendingSession)) return;
        if ("ATTACHMENT".equals(message.wire.packetKind)) {
            Models.AttachmentReference attachment = attachmentMeta(message.plaintext, message.wire);
            if (!canForwardMessage(message, attachment)) {
                batch.failed(null);
                return;
            }
            forwardAttachment(batch, destination, attachment);
            return;
        }
        MessageContext context = new MessageContext(null, true);
        conversationKeys.prepareSend(destination, sendingSession.userId(), sendingIdentity, false, true, new ApiClient.Callback<>() {
            @Override public void onSuccess(ConversationKeyManager.PreparedSend prepared) {
                if (!isChatSessionCurrent(sendingSession)) {
                    prepared.key().close();
                    return;
                }
                cryptoIo.execute(() -> {
                    try {
                        MessageCrypto.EncryptedPacket packet = encryptTextPacket(destination.id, sendingIdentity.deviceId(),
                                message.plaintext, context, prepared);
                        runOnUiThread(() -> enqueueForwardedMessage(batch, destination, packet));
                    } catch (Exception failure) {
                        runOnUiThread(() -> batch.failed(null));
                    }
                });
            }
            @Override public void onFailure(ApiClient.ApiFailure failure) {
                batch.failed(failure);
            }
        });
    }

    private void enqueueForwardedMessage(ForwardBatch batch, Models.Conversation destination, MessageCrypto.EncryptedPacket packet) {
        Session sendingSession = batch.sendingSession;
        if (!isChatSessionCurrent(sendingSession)) return;
        String accountId = sendingSession.userId().toString();
        ChatRepository.Callback<Void> sent = new ChatRepository.Callback<>() {
            @Override public void onSuccess(Void ignored) { batch.sent(); }
            @Override public void onFailure(Exception failure) {
                batch.failed(failure instanceof ApiClient.ApiFailure apiFailure ? apiFailure : null);
            }
        };
        chatRepository.enqueueTextMessage(accountId, destination.id, batch.sendingIdentity.deviceId(), sendingSession.userId(), packet,
                new ChatRepository.Callback<>() {
                    @Override public void onSuccess(Void ignored) {
                        if (isChatSessionCurrent(sendingSession)) {
                            chatRepository.sendOutboxMessage(accountId, packet.clientMessageId(), sent);
                        }
                    }
                    @Override public void onFailure(Exception failure) { sent.onFailure(failure); }
                });
    }

    private void forwardAttachment(ForwardBatch batch, Models.Conversation destination, Models.AttachmentReference attachment) {
        Session sendingSession = batch.sendingSession;
        DeviceIdentityManager.DeviceIdentity sendingIdentity = batch.sendingIdentity;
        batch.progress("Đang mở tệp gốc…");
        attachmentDownloader.openForForwarding(batch.source.id, attachment, sendingIdentity, null,
                percent -> runOnUiThread(() -> batch.progress("Đang đọc và mã hóa tệp · " + percent + "%")),
                new AttachmentDownloader.ForwardCallback() {
                @Override public void onSuccess(ForwardAttachmentSource input) {
                    if (activityStopped || !isChatSessionCurrent(sendingSession)) {
                        input.close();
                        batch.clearProgress();
                        return;
                    }
                    if (isMessageRecalled(batch.message.wire)) {
                        input.close();
                        batch.clearProgress();
                        showToast(MESSAGE_RECALLED_TEXT);
                        return;
                    }
                    trackAttachmentUpload(destination, sendingSession, null, attachment.mimeType(),
                            input::close, (ids, callback) -> attachmentTransfer.forward(input, attachment,
                                    destination, sendingSession.userId(), sendingIdentity, ids, callback),
                            new AttachmentTransfer.Callback() {
                                @Override public void onProgress(String status) {
                                    runOnUiThread(() -> batch.progress(status));
                                }
                                @Override public void onBytesSent(long sent, long total) {
                                    if (total > 0) batch.progress("Đang gửi vào cuộc trò chuyện · " + (100L * sent / total) + "%");
                                }
                                @Override public void onSuccess(Models.WireMessage message) { runOnUiThread(batch::sent); }
                                @Override public void onFailure(String message) { runOnUiThread(() -> batch.failed(null, message)); }
                                @Override public void onFailure(ApiClient.ApiFailure failure) {
                                    runOnUiThread(() -> batch.failed(failure));
                                }
                                @Override public void onCancelled() { batch.clearProgress(); }
                            });
                }
                @Override public void onFailure(ApiClient.ApiFailure failure) { batch.failed(failure); }
                @Override public void onFailure(String error) { batch.failed(null, error); }
                });
    }

    private void showForwardFailure(Models.Conversation source, Session sendingSession, ApiClient.ApiFailure failure) {
        if (!isChatSessionCurrent(sendingSession)) return;
        if (selectedConversation != null && source.id.equals(selectedConversation.id)) setChatStatus("");
        if (failure == null) {
            showToast("Không thể chuyển tiếp. Hãy thử lại.");
        } else {
            showFailureToast(failure, "Không thể chuyển tiếp. Hãy thử lại.");
            handleAuthFailure(failure);
        }
    }

    private View attachmentMessageContent(Models.WireMessage message,
            Models.AttachmentReference attachment, boolean own, int maxWidth) {
        if (isVideoAttachment(attachment)) return videoAttachmentBubble(message, attachment, maxWidth);
        if (isImageAttachment(attachment)) return imageAttachmentBubble(message, attachment, maxWidth);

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
        TextView fileName = Ui.body(this, attachment.name());
        fileName.setTextSize(16);
        fileName.setMaxLines(1);
        fileName.setEllipsize(android.text.TextUtils.TruncateAt.END);
        fileName.setMaxWidth(Math.max(Ui.dp(this, 76), maxWidth - Ui.dp(this, 88)));
        String size = formatAttachmentSize(attachment.originalSize());
        TextView fileSize = Ui.muted(this, size);
        fileSize.setTextSize(12);
        fileSize.setMaxLines(1);
        fileSize.setEllipsize(android.text.TextUtils.TruncateAt.END);
        fileDetails.addView(fileName, Ui.matchWidthWrap());
        fileDetails.addView(fileSize, Ui.matchWidthWrap());
        fileCard.addView(fileDetails, Ui.wrap());
        return fileCard;
    }

    private FrameLayout videoThumbnailTile(AttachmentPreview preview, int maxWidth) {
        Bitmap frame = preview == null ? null : preview.bitmap();
        int width = Math.min(maxWidth, Ui.dp(this, 246));
        int height = frame == null ? width * 9 / 16 : Math.round((float) width * frame.getHeight() / frame.getWidth());
        height = Math.max(width * 9 / 16, Math.min(height, Ui.dp(this, 410)));

        FrameLayout tile = new FrameLayout(this);
        GradientDrawable background = new GradientDrawable();
        background.setColor(getColor(R.color.primary_dark));
        background.setCornerRadius(Ui.dp(this, 12));
        tile.setBackground(background);
        tile.setClipToOutline(true);

        ImageView thumbnail = new ImageView(this);
        thumbnail.setScaleType(ImageView.ScaleType.CENTER_CROP);
        thumbnail.setImageBitmap(frame);
        thumbnail.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        tile.addView(thumbnail, new FrameLayout.LayoutParams(width, height));

        if (preview != null && preview.durationMs() > 0) {
            TextView badge = Ui.muted(this, VideoAttachmentDialog.formatTime(preview.durationMs()));
            badge.setTextColor(Color.WHITE);
            badge.setTextSize(12);
            badge.setPadding(Ui.dp(this, 7), Ui.dp(this, 3), Ui.dp(this, 7), Ui.dp(this, 3));
            badge.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            GradientDrawable badgeBackground = new GradientDrawable();
            badgeBackground.setCornerRadius(Ui.dp(this, 5));
            badgeBackground.setColor(0xB3000000);
            badge.setBackground(badgeBackground);
            FrameLayout.LayoutParams badgeLayout = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.START);
            badgeLayout.setMarginStart(Ui.dp(this, 8));
            badgeLayout.topMargin = Ui.dp(this, 8);
            tile.addView(badge, badgeLayout);
        }
        return tile;
    }

    private View videoAttachmentBubble(Models.WireMessage message, Models.AttachmentReference attachment, int maxWidth) {
        AttachmentPreview preview = attachmentPreviews.get(attachment.attachmentId());
        FrameLayout tile = videoThumbnailTile(preview, maxWidth);
        ImageView play = new ImageView(this);
        play.setImageResource(android.R.drawable.ic_media_play);
        play.setColorFilter(Color.WHITE);
        play.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        play.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        play.setTag("video-play:" + message.id);
        GradientDrawable playBackground = new GradientDrawable();
        playBackground.setShape(GradientDrawable.OVAL);
        playBackground.setColor(0xB3000000);
        play.setBackground(playBackground);
        int playSize = Ui.dp(this, 46);
        tile.addView(play, new FrameLayout.LayoutParams(playSize, playSize, Gravity.CENTER));

        AttachmentProgress progress = new AttachmentProgress(this, "Đang lưu video");
        progress.setTag("video-save-progress:" + message.id);
        int ringSize = Ui.dp(this, AttachmentProgress.DIAMETER_DP);
        tile.addView(progress, new FrameLayout.LayoutParams(ringSize, ringSize, Gravity.CENTER));
        MediaSave save = mediaSaves.get(attachment.attachmentId());
        boolean saving = save != null && message.id.equals(save.messageId) && isChatSessionCurrent(save.owner);
        showVideoSaveProgress(tile, message.id, saving ? save.percent : -1);

        String description = "Phát video " + attachment.name();
        if (preview != null && preview.durationMs() > 0) {
            description += ", " + VideoAttachmentDialog.formatTime(preview.durationMs());
        }
        tile.setContentDescription(description);
        if (preview == null || preview.bitmap() == null) {
            ensureAttachmentPreview(message, attachment, true);
        }
        return tile;
    }

    private static void showVideoSaveProgress(View root, UUID messageId, int percent) {
        AttachmentProgress ring = root.findViewWithTag("video-save-progress:" + messageId);
        if (ring == null) return;
        boolean saving = percent >= 0;
        if (saving) ring.setPercent(percent);
        ring.setVisibility(saving ? View.VISIBLE : View.GONE);
        View play = root.findViewWithTag("video-play:" + messageId);
        if (play != null) play.setVisibility(saving ? View.GONE : View.VISIBLE);
    }

    private View attachmentUploadBubble(DecryptedMessage message) {
        AttachmentUploadEntity upload = message.attachmentUpload;
        AttachmentUploadUi state = activeAttachmentUploads.get(upload.clientMessageId);
        LinearLayout outer = Ui.row(this, 0);
        if (state == null) {
            outer.setVisibility(View.GONE);
            return outer;
        }
        outer.setGravity(Gravity.END);
        outer.setPadding(0, Ui.dp(this, 4), 0, Ui.dp(this, 4));
        LinearLayout bubble = Ui.column(this, 3);
        outer.addView(bubble, Ui.wrap());

        AttachmentProgress progress = new AttachmentProgress(this, "Đang gửi");
        progress.setTag("upload-progress:" + upload.clientMessageId);
        progress.setPercent(state.percent);
        int ringSize = Ui.dp(this, AttachmentProgress.DIAMETER_DP);
        if (state.video) {
            int maxWidth = Math.max(Ui.dp(this, 172), getResources().getDisplayMetrics().widthPixels - Ui.dp(this, 112));
            FrameLayout tile = videoThumbnailTile(state.preview, maxWidth);
            tile.addView(progress, new FrameLayout.LayoutParams(ringSize, ringSize, Gravity.CENTER));
            bubble.addView(tile, Ui.wrap());
        } else {
            LinearLayout content = Ui.row(this, 8);
            content.setGravity(Gravity.CENTER_VERTICAL);
            content.setBackgroundResource(R.drawable.bg_message_self);
            content.addView(progress, new LinearLayout.LayoutParams(ringSize, ringSize));
            TextView label = Ui.body(this, "Đang gửi tệp…");
            label.setTextColor(Color.WHITE);
            content.addView(label, Ui.wrap());
            bubble.addView(content, Ui.wrap());
        }
        addMessageTime(bubble, formatMessageTime(message), true, true);
        return outer;
    }

    private View imageAttachmentBubble(Models.WireMessage message, Models.AttachmentReference attachment, int maxWidth) {
        FrameLayout frame = new FrameLayout(this);
        frame.setTag(imagePreviewTag(message.id));
        frame.setBackgroundResource(R.drawable.bg_attachment_image);
        frame.setClipToOutline(true);

        AttachmentPreview cached = attachmentPreviews.get(attachment.attachmentId());
        Bitmap preview = cached == null ? null : cached.bitmap();
        if (preview != null && !preview.isRecycled()) {
            int imageWidth = Math.max(Ui.dp(this, 172), Math.min(maxWidth, Ui.dp(this, 280)));
            float imageAspectRatio = (float) preview.getHeight() / Math.max(1, preview.getWidth());
            int imageHeight = Math.max(1, Math.round(imageWidth * imageAspectRatio));
            int maxImageHeight = Ui.dp(this, 480);
            if (imageHeight > maxImageHeight) {
                imageHeight = maxImageHeight;
                imageWidth = Math.max(1, Math.round(imageHeight / imageAspectRatio));
            }

            frame.setContentDescription("Ảnh: " + attachment.name());

            ImageView image = new ImageView(this);
            image.setImageBitmap(preview);
            image.setScaleType(ImageView.ScaleType.FIT_CENTER);
            frame.addView(image, new FrameLayout.LayoutParams(imageWidth, imageHeight));
            return frame;
        }

        int previewWidth = Math.max(Ui.dp(this, 172), Math.min(maxWidth, Ui.dp(this, 280)));
        markAttachmentPreviewOffline(attachment.attachmentId());
        boolean failed = attachmentPreviewFailures.contains(attachment.attachmentId());
        String failureMessage = attachmentPreviewOfflineFailures.contains(attachment.attachmentId())
                ? "Cần kết nối mạng để tải ảnh"
                : attachmentPreviewServerFailures.contains(attachment.attachmentId())
                        ? "Không kết nối được máy chủ · chạm để thử lại"
                        : "Không tải được ảnh · chạm để thử lại";
        TextView state = Ui.muted(this, failed ? failureMessage : "");
        state.setGravity(Gravity.CENTER);
        state.setMaxWidth(previewWidth);
        state.setPadding(Ui.dp(this, 12), Ui.dp(this, 8), Ui.dp(this, 12), Ui.dp(this, 8));
        frame.addView(state, new FrameLayout.LayoutParams(
                previewWidth, Ui.dp(this, 180), Gravity.CENTER));
        frame.setContentDescription("Ảnh trong tin nhắn: " + attachment.name());
        if (failed && !attachmentPreviewOfflineFailures.contains(attachment.attachmentId())) {
            frame.setOnClickListener(view -> {
                attachmentPreviewFailures.remove(attachment.attachmentId());
                attachmentPreviewOfflineFailures.remove(attachment.attachmentId());
                attachmentPreviewServerFailures.remove(attachment.attachmentId());
                ensureAttachmentPreview(message, attachment, false);
                refreshVisibleImageMessage(message.id);
            });
        } else if (!failed) {
            ensureAttachmentPreview(message, attachment, false);
        }
        return frame;
    }

    private static String imagePreviewTag(UUID messageId) {
        return "image-preview:" + messageId;
    }

    private void refreshVisibleImageMessage(UUID messageId) {
        ListView timeline = conversationTimelineView;
        if (timeline == null || conversationSearchActive) return;
        View preview = timeline.findViewWithTag(imagePreviewTag(messageId));
        if (preview == null) return;
        int position = timeline.getPositionForView(preview);
        if (position < 0 || position >= conversationTimelineRows.size()) return;
        TimelineRow row = conversationTimelineRows.get(position);
        if (row.dateHeader || row.message == null || !messageId.equals(row.message.wire.id)) return;
        View child = timeline.getChildAt(position - timeline.getFirstVisiblePosition());
        if (child instanceof LinearLayout outer) {
            // Keep the ListView child in place even when the new image changes the row's dimensions.
            outer.removeAllViews();
            outer.setClipChildren(true);
            bindMessageBubble(outer, row.message);
        }
    }

    private boolean markAttachmentPreviewOffline(UUID attachmentId) {
        if (networkAvailable || attachmentPreviewDownloads.contains(attachmentId)) return false;
        attachmentPreviewFailures.add(attachmentId);
        attachmentPreviewOfflineFailures.add(attachmentId);
        return true;
    }

    private void ensureAttachmentPreview(
            Models.WireMessage message, Models.AttachmentReference attachment, boolean video) {
        UUID attachmentId = attachment.attachmentId();
        Session requestedSession = session;
        Models.Conversation requestedConversation = selectedConversation;
        if (identity == null || attachmentDownloader == null
                || requestedConversation == null || !isChatSessionCurrent(requestedSession)
                || attachmentPreviews.get(attachmentId) != null || isMessageRecalled(message)
                || attachmentPreviewDownloads.contains(attachmentId)
                || attachmentPreviewFailures.contains(attachmentId)) return;

        attachmentPreviewDownloads.add(attachmentId);
        if (video) {
            VideoAttachmentCache.Entry disk = videoAttachmentCache.entry(
                    requestedSession, requestedConversation.id, message.id, attachment);
            loadVideoPoster(requestedConversation, requestedSession, message, attachment, disk);
            return;
        }
        BiConsumer<AttachmentPreview, AttachmentDownloader.FailureReason> finish = (preview, reason) ->
                mainHandler.post(() -> finishAttachmentPreview(requestedConversation.id, requestedSession,
                        message, attachment, preview, reason));
        attachmentDownloader.downloadAndDecryptPreview(requestedConversation.id, attachment, identity,
                new AttachmentDownloader.Callback() {
                    @Override public void onProgress(String ignored) { }

                    @Override public void onSuccess(File decryptedFile) {
                        try {
                            imagePreviewIo.execute(() -> {
                                AttachmentPreview decoded = null;
                                try {
                                    decoded = decodeImagePreview(decryptedFile);
                                } catch (RuntimeException unavailable) {
                                    // A damaged thumbnail must leave the conversation usable.
                                } finally {
                                    decryptedFile.delete();
                                    finish.accept(decoded, AttachmentDownloader.FailureReason.OTHER);
                                }
                            });
                        } catch (RejectedExecutionException closed) {
                            decryptedFile.delete();
                            finish.accept(null, AttachmentDownloader.FailureReason.OTHER);
                        }
                    }

                    @Override public void onFailure(String ignored) {
                        onFailure(ignored, AttachmentDownloader.FailureReason.OTHER);
                    }

                    @Override public void onFailure(String ignored, AttachmentDownloader.FailureReason reason) {
                        finish.accept(null, reason);
                    }
                });
    }

    private void loadVideoPoster(Models.Conversation conversation, Session owner, Models.WireMessage message,
            Models.AttachmentReference attachment, VideoAttachmentCache.Entry disk) {
        UUID attachmentId = attachment.attachmentId();
        try {
            videoCacheIo.execute(() -> {
                Models.VideoPoster poster = disk.readPoster();
                Bitmap bitmap = VideoPosters.decode(poster);
                if (bitmap == null) {
                    poster = attachment.videoPoster();
                    bitmap = VideoPosters.decode(poster);
                    if (bitmap != null) disk.storePoster(poster);
                }
                Models.AttachmentReference streaming = disk.playbackReference();
                boolean cachedVideo = bitmap == null && streaming != null && disk.hasCompleteVideo();
                AttachmentPreview preview = bitmap == null ? null
                        : new AttachmentPreview(bitmap, poster.durationMs(), streaming);
                runOnUiThread(() -> {
                    if (!isChatSessionCurrent(owner) || isMessageRecalled(message) || !disk.isUsable()) {
                        if (preview != null) preview.bitmap().recycle();
                        if (isChatSessionCurrent(owner)) attachmentPreviewDownloads.remove(attachmentId);
                        return;
                    }
                    if (preview != null) {
                        finishAttachmentPreview(conversation.id, owner, message, attachment, preview,
                                AttachmentDownloader.FailureReason.OTHER);
                    } else if (!networkAvailable && !cachedVideo) {
                        finishAttachmentPreview(conversation.id, owner, message, attachment, null,
                                AttachmentDownloader.FailureReason.NETWORK_UNAVAILABLE);
                    } else if (videoThumbnailInFlight != null || selectedConversation == null
                            || !conversation.id.equals(selectedConversation.id)) {
                        attachmentPreviewDownloads.remove(attachmentId);
                    } else if (streaming == null) {
                        downloadLegacyVideoPreview(conversation, owner, message, attachment, disk, null);
                    } else {
                        videoThumbnailInFlight = attachmentId;
                        fetchVideoPoster(conversation, owner, message, streaming, disk);
                    }
                });
            });
        } catch (RejectedExecutionException closed) {
            attachmentPreviewDownloads.remove(attachmentId);
        }
    }

    private void fetchVideoPoster(Models.Conversation conversation, Session owner, Models.WireMessage message,
            Models.AttachmentReference streaming, VideoAttachmentCache.Entry disk) {
        BiConsumer<AttachmentPreview, AttachmentDownloader.FailureReason> finish = (preview, reason) ->
                runOnUiThread(() -> finishAttachmentPreview(conversation.id, owner, message, streaming,
                        preview, reason));
        attachmentDownloader.openVideoSource(conversation.id, streaming, identity, disk, false,
                new AttachmentDownloader.VideoCallback() {
                    @Override public void onSuccess(VerifiedVideoSource source) {
                        if (!isChatSessionCurrent(owner) || isMessageRecalled(message)) {
                            source.close();
                            finish.accept(null, AttachmentDownloader.FailureReason.OTHER);
                            return;
                        }
                        try {
                            imagePreviewIo.execute(() -> {
                                AttachmentPreview preview = null;
                                try (source; MediaMetadataRetriever reader = new MediaMetadataRetriever()) {
                                    reader.setDataSource(source);
                                    preview = readVideoPreview(reader);
                                    cacheVideoPoster(disk, preview);
                                } catch (Exception unavailable) {
                                    // Viewing can still succeed when a preview cannot be decoded.
                                }
                                finish.accept(preview, AttachmentDownloader.FailureReason.OTHER);
                            });
                        } catch (RejectedExecutionException closed) {
                            source.close();
                            finish.accept(null, AttachmentDownloader.FailureReason.OTHER);
                        }
                    }

                    @Override public void onFailure(String ignored, AttachmentDownloader.FailureReason reason) {
                        finish.accept(null, reason);
                    }
                });
    }

    private static void cacheVideoPoster(VideoAttachmentCache.Entry disk, AttachmentPreview preview) {
        if (preview == null) return;
        try {
            disk.storePoster(VideoPosters.encode(preview.bitmap(), preview.durationMs()));
        } catch (RuntimeException unavailable) {
            // Keep the in-memory preview when the disk copy cannot be encoded.
        }
    }

    private void downloadLegacyVideoPreview(Models.Conversation conversation, Session owner, Models.WireMessage message,
            Models.AttachmentReference attachment, VideoAttachmentCache.Entry disk, VideoPreviewPlayback playback) {
        LegacyVideoKey key = new LegacyVideoKey(conversation.id, owner.userId(), owner.deviceId(), attachment);
        LegacyVideoDownload pending = legacyVideoDownloads.get(key);
        if (pending != null) {
            if (playback != null) {
                pending.playback = playback;
                playback.dialog().setDownloadProgress(pending.percent);
            }
            return;
        }

        UUID attachmentId = attachment.attachmentId();
        LegacyVideoDownload download = new LegacyVideoDownload();
        download.playback = playback;
        legacyVideoDownloads.put(key, download);
        attachmentPreviewDownloads.add(attachmentId);
        if (videoThumbnailInFlight == null) videoThumbnailInFlight = attachmentId;
        if (playback != null) playback.dialog().setDownloadProgress(0);
        attachmentDownloader.downloadVideoPreview(conversation.id, attachment, identity, disk,
                new AttachmentDownloader.Callback() {
                    @Override public void onProgress(String ignored) { }

                    @Override public void onChunksDownloaded(int completed, int total) {
                        runOnUiThread(() -> {
                            if (legacyVideoDownloads.get(key) != download) return;
                            download.percent = (int) (100L * completed / total);
                            VideoPreviewPlayback viewer = download.playback;
                            if (viewer != null && viewer.stillShowing().getAsBoolean()) {
                                viewer.dialog().setDownloadProgress(download.percent);
                            }
                        });
                    }

                    @Override public void onSuccess(File file) {
                        onSuccess(file, List.of());
                    }

                    @Override public void onSuccess(File file, List<String> verifiedChunkSha256) {
                        try {
                            imagePreviewIo.execute(() -> {
                                AttachmentPreview frame = decodeVideoThumbnail(file);
                                cacheVideoPoster(disk, frame);
                                Models.AttachmentReference verified = attachment.withChunkSha256(verifiedChunkSha256);
                                AttachmentPreview decoded = frame == null || !VerifiedVideoSource.canRead(verified)
                                        ? frame : new AttachmentPreview(frame.bitmap(), frame.durationMs(), verified);
                                runOnUiThread(() -> {
                                    if (!legacyVideoDownloads.remove(key, download)) {
                                        file.delete();
                                        if (decoded != null) decoded.bitmap().recycle();
                                        return;
                                    }
                                    finishAttachmentPreview(conversation.id, owner, message, attachment, decoded,
                                            AttachmentDownloader.FailureReason.OTHER);
                                    VideoPreviewPlayback viewer = download.playback;
                                    if (viewer != null && viewer.stillShowing().getAsBoolean()) {
                                        viewer.dialog().play(file);
                                    } else {
                                        file.delete();
                                    }
                                });
                            });
                        } catch (RejectedExecutionException closed) {
                            file.delete();
                            onFailure("Không thể mở video. Hãy thử lại.");
                        }
                    }

                    @Override public void onFailure(String userMessage) {
                        onFailure(userMessage, AttachmentDownloader.FailureReason.OTHER);
                    }

                    @Override public void onFailure(String userMessage, AttachmentDownloader.FailureReason reason) {
                        runOnUiThread(() -> {
                            if (!legacyVideoDownloads.remove(key, download)) return;
                            finishAttachmentPreview(conversation.id, owner, message, attachment, null, reason);
                            if (download.playback != null) download.playback.reportFailure().accept(userMessage);
                        });
                    }
                });
    }

    private void finishAttachmentPreview(UUID conversationId, Session requestedSession, Models.WireMessage message,
            Models.AttachmentReference attachment, AttachmentPreview preview, AttachmentDownloader.FailureReason reason) {
        UUID attachmentId = attachment.attachmentId();
        attachmentPreviewDownloads.remove(attachmentId);
        boolean videoFinished = attachmentId.equals(videoThumbnailInFlight);
        if (videoFinished) videoThumbnailInFlight = null;
        boolean currentMessage = isChatSessionCurrent(requestedSession) && !isMessageRecalled(message);
        if (!currentMessage) {
            if (preview != null) preview.bitmap().recycle();
        } else {
            attachmentPreviewOfflineFailures.remove(attachmentId);
            attachmentPreviewServerFailures.remove(attachmentId);
            if (preview != null) {
                attachmentPreviewFailures.remove(attachmentId);
                attachmentPreviews.put(attachmentId, preview);
            } else {
                attachmentPreviewFailures.add(attachmentId);
                if (reason == AttachmentDownloader.FailureReason.NETWORK_UNAVAILABLE) {
                    attachmentPreviewOfflineFailures.add(attachmentId);
                } else if (reason == AttachmentDownloader.FailureReason.SERVER_UNAVAILABLE) {
                    attachmentPreviewServerFailures.add(attachmentId);
                }
            }
        }
        if (selectedConversation == null || conversationTimelineAdapter == null || isFinishing() || isDestroyed()) return;
        boolean currentConversation = conversationId.equals(selectedConversation.id);
        if (!isVideoAttachment(attachment)) {
            if (currentMessage && currentConversation) refreshVisibleImageMessage(message.id);
        } else if (currentConversation || videoFinished) {
            conversationTimelineAdapter.notifyDataSetChanged();
        }
    }

    private AttachmentPreview decodeImagePreview(File file) {
        Bitmap bitmap = decodeAttachmentPreview(file, Ui.dp(this, 280), Ui.dp(this, 480));
        return bitmap == null ? null : new AttachmentPreview(bitmap, 0);
    }

    private static AttachmentPreview decodeVideoThumbnail(File file) {
        try (MediaMetadataRetriever video = new MediaMetadataRetriever()) {
            video.setDataSource(file.getAbsolutePath());
            return readVideoPreview(video);
        } catch (Exception unavailable) {
            return null;
        }
    }

    private static AttachmentPreview readVideoPreview(MediaMetadataRetriever video) {
        String duration = video.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
        long durationMs = duration == null ? 0 : Long.parseLong(duration);
        Bitmap bitmap = video.getScaledFrameAtTime(-1, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 640, 640);
        return bitmap == null ? null : new AttachmentPreview(bitmap, durationMs);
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

    private boolean isImageAttachment(Models.AttachmentReference attachment) {
        if (attachment.mimeType() != null && attachment.mimeType().toLowerCase(Locale.ROOT).startsWith("image/")) {
            return true;
        }
        String name = attachment.name() == null ? "" : attachment.name().toLowerCase(Locale.ROOT);
        return name.endsWith(".jpg") || name.endsWith(".jpeg") || name.endsWith(".png")
                || name.endsWith(".gif") || name.endsWith(".webp") || name.endsWith(".bmp")
                || name.endsWith(".heic") || name.endsWith(".heif") || name.endsWith(".avif");
    }

    private boolean isVideoAttachment(Models.AttachmentReference attachment) {
        String mime = attachment.mimeType() == null ? "" : attachment.mimeType().toLowerCase(Locale.ROOT);
        if (mime.startsWith("video/")) return true;
        if (mime.startsWith("image/") || attachment.name() == null) return false;
        String name = attachment.name().toLowerCase(Locale.ROOT);
        int dot = name.lastIndexOf('.');
        if (dot < 0) return false;
        String extensionType = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substring(dot + 1));
        return extensionType != null && extensionType.startsWith("video/");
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
        if (!requireNetworkForAction()) return;
        String accountId = currentAccountId();
        if (accountId == null) return;
        chatRepository.retryOutboxMessage(accountId, clientMessageId, new ChatRepository.Callback<>() {
            @Override public void onSuccess(Void ignored) {
                chatRepository.sendOutboxMessage(accountId, clientMessageId, new ChatRepository.Callback<>() {
                    @Override public void onSuccess(Void sent) { }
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
        boolean own = isOwnMessage(message.wire);
        if (own) return "Bạn";
        if (!"GROUP".equals(conversation.type)) return conversationRowTitle(conversation);
        UUID senderUserId = message.wire.senderUserId;
        if (senderUserId == null) senderUserId = chatSenderUsersByDevice.get(message.wire.senderDeviceId);
        String name = senderUserId == null ? null : conversation.memberDisplayNames.get(senderUserId);
        return name == null || name.isBlank() ? "Thành viên" : name;
    }

    private String avatarNameForMessage(DecryptedMessage message, String senderName) {
        boolean own = isOwnMessage(message.wire);
        if (own && profile != null && profile.displayName != null && !profile.displayName.isBlank()) {
            return profile.displayName;
        }
        if (own) return "Bạn";
        if (selectedConversation != null && "GROUP".equals(selectedConversation.type)) return senderName;
        return selectedConversation == null ? senderName : conversationRowTitle(selectedConversation);
    }

    private View messageAvatar(DecryptedMessage message, String avatarName) {
        boolean own = isOwnMessage(message.wire);
        HomeListAvatar avatar = homeListAvatar(avatarName);
        if (own && ownAvatarBitmap != null && !ownAvatarBitmap.isRecycled()) {
            avatar.showBitmap(ownAvatarBitmap);
            return avatar;
        }
        if (!own) {
            UUID peerUserId = null;
            if (selectedConversation != null && "GROUP".equals(selectedConversation.type)) {
                peerUserId = message.wire.senderUserId;
                if (peerUserId == null) peerUserId = chatSenderUsersByDevice.get(message.wire.senderDeviceId);
            } else {
                peerUserId = directConversationPeer(selectedConversation);
            }
            if (peerUserId != null) {
                bindPeerAvatar(avatar, peerUserId, avatarName);
                if (selectedConversation != null && "GROUP".equals(selectedConversation.type)) {
                    UUID memberId = peerUserId;
                    UUID groupId = selectedConversation.id;
                    avatar.setContentDescription("Xem thông tin " + avatarName);
                    avatar.setOnClickListener(view -> showPersonProfileDialog(memberId, avatarName, null, groupId));
                }
            }
        }
        return avatar;
    }

    private boolean isOwnMessage(Models.WireMessage message) {
        if (message == null) return false;
        if (session != null && message.senderUserId != null) {
            return session.userId().equals(message.senderUserId);
        }
        return identity != null && message.senderDeviceId != null
                && message.senderDeviceId.equals(identity.deviceId());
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
        if (isMessageRecalled(message.wire)) return MESSAGE_RECALLED_TEXT;
        if (message.decryptionFailed) return "Không thể giải mã tin nhắn.";
        if (!"ATTACHMENT".equals(message.wire.packetKind)) {
            return message.plaintext;
        }
        Models.AttachmentReference meta = attachmentMeta(message.plaintext, message.wire);
        return meta == null ? "Tệp đính kèm" : meta.name();
    }

    private Models.AttachmentReference attachmentMeta(String plaintext, Models.WireMessage message) {
        try {
            JSONObject payload = new JSONObject(plaintext);
            JSONArray files = payload.getJSONArray("files");
            if (!"attachment".equals(payload.getString("kind")) || files.length() != 1 || message.attachmentIds.size() != 1) return null;
            JSONObject file = files.getJSONObject(0);
            UUID id = UUID.fromString(file.getString("attachmentId"));
            long size = file.getLong("originalSize");
            int count = file.getInt("chunkCount");
            String digest = file.getString("ciphertextSha256");
            if (!id.equals(message.attachmentIds.get(0)) || size < 1 || count < 1
                    || com.chatapp.android.crypto.Base64Url.decode(digest).length != 32) return null;
            return new Models.AttachmentReference(id, message.keyId, message.senderDeviceId,
                    file.getString("name"), file.getString("mimeType"), size, count, digest,
                    videoChunkHashes(file.optJSONArray("chunkSha256"), count),
                    VideoPosters.fromJson(file.optJSONObject("videoPoster")));
        } catch (Exception ignored) {
            return null;
        }
    }

    private static List<String> videoChunkHashes(JSONArray hashes, int count) {
        if (hashes == null || hashes.length() != count || count > AttachmentCrypto.MAX_VIDEO_CHUNK_HASHES) {
            return List.of();
        }
        List<String> ordered = new ArrayList<>(count);
        for (int index = 0; index < count; index++) {
            Object value = hashes.opt(index);
            if (!(value instanceof String hash) || hash.length() != 43) return List.of();
            ordered.add(hash);
        }
        return ordered;
    }

    private Consumer<Runnable> attachmentDownloadAction(Models.Conversation conversation,
            Models.WireMessage message, Models.AttachmentReference attachment) {
        Session downloadingSession = session;
        int generation = conversationViewGeneration;
        return finished -> {
            if (isCurrentMessageView(conversation, generation, downloadingSession) && !isMessageRecalled(message)) {
                saveMedia(conversation, message, attachment, downloadingSession, finished);
            } else {
                finished.run();
            }
        };
    }

    private void saveMedia(Models.Conversation conversation, Models.WireMessage message,
            Models.AttachmentReference attachment, Session owner, Runnable finished) {
        int generation = conversationViewGeneration;
        UUID attachmentId = attachment.attachmentId();
        MediaSave previous = mediaSaves.get(attachmentId);
        if ((previous != null && isChatSessionCurrent(previous.owner)) || !requireNetworkForAction()) {
            finished.run();
            return;
        }
        boolean video = isVideoAttachment(attachment);
        String mediaName = video ? "video" : "ảnh";
        MediaSave save = new MediaSave(owner, conversation.id, message.id);
        mediaSaves.put(attachmentId, save);
        AttachmentDownloader.MediaSaveCallback callback = new AttachmentDownloader.MediaSaveCallback() {
            @Override public void onChunksDownloaded(int completed, int total) {
                if (!video) return;
                runOnUiThread(() -> {
                    if (mediaSaves.get(attachmentId) != save || !isChatSessionCurrent(owner)) return;
                    int percent = (int) (100L * completed / total);
                    if (percent != save.percent) {
                        save.percent = percent;
                        renderVideoSave(save, percent);
                    }
                });
            }

            @Override public void onSaved(Uri savedUri, String directoryName) {
                runOnUiThread(() -> finishMediaSave(attachmentId, save, video, finished,
                        () -> {
                            showToast("Đã lưu " + mediaName + " vào thư mục " + directoryName + ".");
                            if (video && isCurrentMessageView(conversation, generation, owner)) {
                                Runnable open = () -> openSavedVideo(savedUri, directoryName);
                                savedVideoActions.put(message.id, open);
                                if (videoAttachmentDialog != null && videoAttachmentDialog.isShowing()
                                        && videoAttachmentDialog.messageId().equals(message.id)) {
                                    videoAttachmentDialog.showSavedVideoAction(open);
                                }
                            }
                        }));
            }

            @Override public void onFailure(String userMessage) {
                runOnUiThread(() -> finishMediaSave(attachmentId, save, video, finished,
                        () -> showFailureToast(userMessage, "Không thể lưu " + mediaName + ". Hãy thử lại.")));
            }
        };
        if (video) {
            renderVideoSave(save, save.percent);
            VideoAttachmentCache.Entry disk = videoAttachmentCache.entry(owner, conversation.id, message.id, attachment);
            attachmentDownloader.saveVideoToGallery(conversation.id, attachment, identity, disk, callback);
        } else {
            attachmentDownloader.saveImageToGallery(conversation.id, attachment, identity, callback);
        }
    }

    private void renderVideoSave(MediaSave save, int percent) {
        if (!isChatSessionCurrent(save.owner)) return;
        if (videoAttachmentDialog != null && videoAttachmentDialog.messageId().equals(save.messageId)) {
            videoAttachmentDialog.setSaveProgress(percent);
        }
        if (conversationTimelineView != null && selectedConversation != null
                && save.conversationId.equals(selectedConversation.id)) {
            showVideoSaveProgress(conversationTimelineView, save.messageId, percent);
        }
    }

    private void finishMediaSave(UUID attachmentId, MediaSave save, boolean video, Runnable finished, Runnable feedback) {
        finished.run();
        if (!mediaSaves.remove(attachmentId, save)) return;
        if (video) renderVideoSave(save, -1);
        if (!activityStopped && isChatSessionCurrent(save.owner)) feedback.run();
    }

    private void openSavedVideo(Uri savedUri, String directoryName) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW).setDataAndType(savedUri, "video/*")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
        } catch (android.content.ActivityNotFoundException | SecurityException unavailable) {
            showToast("Hãy mở video trong thư mục " + directoryName + ".");
        }
    }

    private void downloadAttachment(Models.AttachmentReference meta) {
        UUID attachmentId = meta.attachmentId();
        if (selectedConversation == null || !requireNetworkForAction() || !attachmentDownloadsInFlight.add(attachmentId)) {
            return;
        }
        setChatStatus("Đang tải và giải mã " + meta.name() + "…");
        AttachmentDownloader.Callback feedback = new AttachmentDownloader.Callback() {
            @Override
            public void onProgress(String status) {
                runOnUiThread(() -> setChatStatus(status));
            }

            @Override
            public void onSuccess(File decryptedFile) {
                runOnUiThread(() -> {
                    attachmentDownloadsInFlight.remove(attachmentId);
                    setChatStatus("");
                    showToast("Đã tải tệp về thiết bị.");
                });
            }

            @Override
            public void onFailure(String userMessage) {
                runOnUiThread(() -> {
                    attachmentDownloadsInFlight.remove(attachmentId);
                    setChatStatus("");
                    showFailureToast(userMessage, "Không thể tải tệp. Hãy thử lại.");
                });
            }
        };
        attachmentDownloader.downloadAndDecrypt(selectedConversation.id, meta, identity, feedback);
    }

    private void viewImageAttachment(DecryptedMessage imageMessage, Models.AttachmentReference attachment) {
        Models.WireMessage message = imageMessage.wire;
        Models.Conversation conversation = selectedConversation;
        Session viewingSession = session;
        var viewingIdentity = identity;
        int generation = conversationViewGeneration;
        if (conversation == null || !isChatSessionCurrent(viewingSession) || isMessageRecalled(message)) return;

        AttachmentPreview cached = attachmentPreviews.get(attachment.attachmentId());
        Bitmap thumbnail = cached == null || cached.bitmap().isRecycled() ? null : cached.bitmap();
        if (thumbnail == null && (viewingIdentity == null || attachmentDownloader == null || !requireNetworkForAction())) return;
        clearReplyJump();
        dismissImageAttachment();
        boolean group = "GROUP".equals(conversation.type);
        String senderName = group ? conversationRowTitle(conversation) : messageAuthorName(conversation, imageMessage);
        View avatar;
        if (group) {
            HomeListAvatar groupAvatar = homeListAvatar(senderName);
            groupAvatar.showResource(GroupAvatarCatalog.drawableFor(conversation.groupAvatarId));
            avatar = groupAvatar;
        } else {
            avatar = messageAvatar(imageMessage, senderName);
        }
        ImageAttachmentDialog viewer = new ImageAttachmentDialog(this, message.id, attachment.name(), senderName,
                avatar, attachmentDownloadAction(conversation, message, attachment));
        imageAttachmentDialog = viewer;
        if (thumbnail != null) viewer.showImage(thumbnail);

        int screenWidth = getResources().getDisplayMetrics().widthPixels;
        int screenHeight = getResources().getDisplayMetrics().heightPixels;
        if (viewingIdentity == null || attachmentDownloader == null || !networkAvailable
                || (thumbnail != null && (thumbnail.getWidth() >= screenWidth || thumbnail.getHeight() >= screenHeight))) return;

        Consumer<Bitmap> displayImage = bitmap -> {
            if (viewer != imageAttachmentDialog || !viewer.isShowing()
                    || !isCurrentMessageView(conversation, generation, viewingSession) || isMessageRecalled(message)) {
                if (bitmap != null) bitmap.recycle();
                return;
            }
            if (bitmap != null) viewer.showImage(bitmap);
            else if (thumbnail == null) {
                dismissImageAttachment();
                showToast("Không thể mở ảnh. Hãy thử lại.");
            }
        };
        attachmentDownloader.downloadAndDecryptPreview(conversation.id, attachment, viewingIdentity,
                new AttachmentDownloader.Callback() {
                    @Override public void onProgress(String ignored) { }

                    @Override public void onSuccess(File decryptedFile) {
                        try {
                            imagePreviewIo.execute(() -> {
                                Bitmap bitmap;
                                try {
                                    bitmap = decodeViewingImage(decryptedFile, screenWidth, screenHeight);
                                } finally {
                                    decryptedFile.delete();
                                }
                                runOnUiThread(() -> displayImage.accept(bitmap));
                            });
                        } catch (RejectedExecutionException closed) {
                            decryptedFile.delete();
                        }
                    }

                    @Override public void onFailure(String ignored) {
                        runOnUiThread(() -> displayImage.accept(null));
                    }
                });
    }

    private Bitmap decodeViewingImage(File file, int maxWidth, int maxHeight) {
        try {
            return ImageDecoder.decodeBitmap(ImageDecoder.createSource(file), (decoder, info, source) -> {
                int width = info.getSize().getWidth();
                int height = info.getSize().getHeight();
                float scale = Math.min((float) maxWidth / width, (float) maxHeight / height);
                if (scale < 1f) decoder.setTargetSize(Math.max(1, Math.round(width * scale)),
                        Math.max(1, Math.round(height * scale)));
            });
        } catch (java.io.IOException | RuntimeException unavailable) {
            return null;
        }
    }

    private void dismissImageAttachment() {
        if (imageAttachmentDialog == null) return;
        imageAttachmentDialog.dismiss();
        imageAttachmentDialog = null;
    }

    private void viewVideoAttachment(Models.WireMessage message, Models.AttachmentReference attachment) {
        Models.Conversation conversation = selectedConversation;
        Session viewingSession = session;
        int generation = conversationViewGeneration;
        if (conversation == null || identity == null || !isChatSessionCurrent(viewingSession)
                || isMessageRecalled(message)) return;
        refreshActiveNetworkState();

        dismissVideoAttachment();
        String name = conversationRowTitle(conversation);
        HomeListAvatar avatar = homeListAvatar(name);
        if ("GROUP".equals(conversation.type)) {
            avatar.showResource(GroupAvatarCatalog.drawableFor(conversation.groupAvatarId));
        } else {
            bindPeerAvatar(avatar, directConversationPeer(conversation), name);
        }
        VideoAttachmentDialog preview = new VideoAttachmentDialog(this, message.id, name, avatar,
                attachmentDownloadAction(conversation, message, attachment), this::showToast);
        videoAttachmentDialog = preview;
        Runnable openSaved = savedVideoActions.get(message.id);
        if (openSaved != null) preview.showSavedVideoAction(openSaved);
        MediaSave currentSave = mediaSaves.get(attachment.attachmentId());
        if (currentSave != null && message.id.equals(currentSave.messageId) && isChatSessionCurrent(currentSave.owner)) {
            preview.setSaveProgress(currentSave.percent);
        }
        BooleanSupplier stillShowing = () -> preview.isShowing() && videoAttachmentDialog == preview
                && isCurrentMessageView(conversation, generation, viewingSession) && !isMessageRecalled(message);
        Consumer<String> reportFailure = userMessage -> runOnUiThread(() -> {
            if (!stillShowing.getAsBoolean()) return;
            dismissVideoAttachment();
            showFailureToast(userMessage, "Không thể tải video. Hãy thử lại.");
        });
        VideoAttachmentCache.Entry disk = videoAttachmentCache.entry(viewingSession, conversation.id, message.id, attachment);
        VideoPreviewPlayback playback = new VideoPreviewPlayback(preview, stillShowing, reportFailure);
        Models.AttachmentReference streaming = videoPlaybackReference(attachment);
        if (streaming != null) {
            openVideoPlayback(conversation.id, streaming, disk, playback);
            return;
        }
        try {
            videoCacheIo.execute(() -> {
                Models.AttachmentReference local = disk.playbackReference();
                runOnUiThread(() -> {
                    if (!stillShowing.getAsBoolean()) return;
                    if (local != null) {
                        openVideoPlayback(conversation.id, local, disk, playback);
                    } else if (networkAvailable) {
                        downloadLegacyVideoPreview(conversation, viewingSession, message, attachment, disk, playback);
                    } else {
                        reportFailure.accept("Hãy kết nối mạng để tải video.");
                    }
                });
            });
        } catch (RejectedExecutionException closed) {
            reportFailure.accept("Không thể mở video. Hãy thử lại.");
        }
    }

    private void openVideoPlayback(UUID conversationId, Models.AttachmentReference streaming,
            VideoAttachmentCache.Entry disk, VideoPreviewPlayback playback) {
        attachmentDownloader.openVideoSource(conversationId, streaming, identity, disk, true,
                new AttachmentDownloader.VideoCallback() {
                    @Override public void onSuccess(VerifiedVideoSource source) {
                        if (playback.stillShowing().getAsBoolean()) playback.dialog().play(source);
                        else source.close();
                    }

                    @Override public void onFailure(String message, AttachmentDownloader.FailureReason reason) {
                        playback.reportFailure().accept(message);
                    }
                });
    }

    private Models.AttachmentReference videoPlaybackReference(Models.AttachmentReference attachment) {
        if (VerifiedVideoSource.canRead(attachment)) return attachment;
        AttachmentPreview cached = attachmentPreviews.get(attachment.attachmentId());
        Models.AttachmentReference verified = cached == null ? null : cached.verifiedVideo();
        if (verified != null && verified.withChunkSha256(attachment.chunkSha256()).equals(attachment)) return verified;
        return null;
    }

    private void dismissVideoAttachment() {
        if (videoAttachmentDialog == null) return;
        videoAttachmentDialog.dismiss();
        videoAttachmentDialog = null;
    }

    private record ChatGalleryTarget(Models.Conversation conversation, int generation, Session session) { }

    private boolean beginChatMediaSelection() {
        if (selectedConversation == null || session == null || !requireNetworkForAction()) return false;
        chatGalleryTarget = new ChatGalleryTarget(selectedConversation, conversationViewGeneration, session);
        return true;
    }

    private void openChatGallery() {
        if (!beginChatMediaSelection()) return;
        try {
            startActivityForResult(new Intent(MediaStore.ACTION_PICK_IMAGES), PICK_CHAT_MEDIA);
            return;
        } catch (android.content.ActivityNotFoundException unavailable) {
            // Older devices may only provide the document picker.
        }
        openDocument("*/*", PICK_CHAT_MEDIA, "image/*", "video/*");
    }

    private void openSavedChatMedia() {
        if (!beginChatMediaSelection()) return;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .putExtra(DocumentsContract.EXTRA_INITIAL_URI, AttachmentDownloader.savedMediaDirectoryUri());
        openDocument(intent, "*/*", PICK_CHAT_MEDIA, "image/*", "video/*");
    }

    private void openDocument(String mimeType, int requestCode, String... mediaTypes) {
        openDocument(new Intent(Intent.ACTION_OPEN_DOCUMENT), mimeType, requestCode, mediaTypes);
    }

    private void openDocument(Intent intent, String mimeType, int requestCode, String... mediaTypes) {
        intent.addCategory(Intent.CATEGORY_OPENABLE)
                .setType(mimeType)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        if (mediaTypes.length != 0) intent.putExtra(Intent.EXTRA_MIME_TYPES, mediaTypes);
        try {
            startActivityForResult(intent, requestCode);
        } catch (android.content.ActivityNotFoundException unavailable) {
            if (requestCode == PICK_CHAT_MEDIA) chatGalleryTarget = null;
            showToast("Không thể mở thư viện trên thiết bị này.");
        }
    }

    private void requestCamera() {
        if (!requireNetworkForAction()) return;
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[] {Manifest.permission.CAMERA}, CAMERA_PERMISSION);
            return;
        }
        takePhoto();
    }

    private void takePhoto() {
        if (!requireNetworkForAction()) return;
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
        if (requestCode == DirectCallController.PERMISSION_REQUEST) {
            directCalls.permissionsResult();
            return;
        }
        if (requestCode == PUSH_PERMISSION) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                PushTokenRegistrar.registerCurrentToken(this);
            }
            return;
        }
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
        IntentResult scan = IntentIntegrator.parseActivityResult(requestCode, resultCode, data);
        if (scan != null) {
            if (scan.getContents() == null) {
                showToast("Đã hủy quét mã QR.");
            } else {
                handleDeviceSwitchQr(scan.getContents());
            }
            return;
        }
        if (requestCode == PICK_CHAT_MEDIA) {
            ChatGalleryTarget target = chatGalleryTarget;
            chatGalleryTarget = null;
            if (resultCode == RESULT_OK && (target == null
                    || !isCurrentMessageView(target.conversation(), target.generation(), target.session()))) {
                showToast("Mở lại cuộc trò chuyện rồi chọn ảnh hoặc video.");
                return;
            }
        }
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
        if (requestCode == PICK_FILE) {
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
        if (!requireNetworkForAction()) return;
        Models.Conversation conversation = selectedConversation;
        if (conversation == null) {
            showToast("Mở một cuộc trò chuyện trước khi chọn tệp.");
            return;
        }
        if (isClosedGroup(conversation)) return;
        Session sendingSession = session;
        DeviceIdentityManager.DeviceIdentity sendingIdentity = identity;
        if (sendingSession == null || sendingIdentity == null) {
            showToast("Vui lòng đăng nhập lại để gửi tệp.");
            return;
        }
        MessageContext context = replyContext;
        if (isPendingDirectConversation(conversation.id)) {
            View send = conversationSendButton;
            createDirectConversationForFirstSend(conversation, sendingSession, send, created -> {
                send.setEnabled(true);
                sendAttachment(source, created, sendingSession, sendingIdentity, context);
            });
            return;
        }
        sendAttachment(source, conversation, sendingSession, sendingIdentity, context);
    }

    private void sendAttachment(Uri source, Models.Conversation conversation, Session sendingSession,
            DeviceIdentityManager.DeviceIdentity sendingIdentity, MessageContext context) {
        trackAttachmentUpload(conversation, sendingSession, source, null, () -> { },
                (ids, callback) -> attachmentTransfer.uploadAndSend(source, conversation, sendingSession.userId(),
                        sendingIdentity, context, ids, callback), new AttachmentTransfer.Callback() {
            @Override
            public void onProgress(String status) {
                if (selectedConversation != null && conversation.id.equals(selectedConversation.id)) setChatStatus(status);
            }

            @Override
            public void onSuccess(Models.WireMessage message) {
                runOnUiThread(() -> {
                    if (context != null && replyContext == context) setReplyContext(null);
                    setChatStatus("");
                    loadMessages(conversation, true);
                });
            }

            @Override
            public void onFailure(ApiClient.ApiFailure failure) {
                runOnUiThread(() -> {
                    setChatStatus("");
                    showFailureToast(failure, "Không thể gửi tệp. Hãy thử lại.");
                    handleAuthFailure(failure);
                });
            }

            @Override
            public void onFailure(String userMessage) {
                runOnUiThread(() -> {
                    setChatStatus("");
                    showFailureToast(userMessage, "Không thể gửi tệp. Hãy thử lại.");
                });
            }

            @Override public void onCancelled() { setChatStatus(""); }
        });
    }

    private void trackAttachmentUpload(Models.Conversation conversation, Session owner, Uri source, String mimeType,
            Runnable discardSource, BiConsumer<AttachmentTransfer.UploadIds, AttachmentTransfer.Callback> start,
            AttachmentTransfer.Callback feedback) {
        if (activityStopped || !isChatSessionCurrent(owner)) {
            discardSource.run();
            feedback.onCancelled();
            return;
        }
        AttachmentTransfer.UploadIds ids = new AttachmentTransfer.UploadIds();
        AttachmentUploadEntity row = new AttachmentUploadEntity();
        row.accountId = owner.userId().toString();
        row.senderDeviceId = owner.deviceId().toString();
        row.conversationId = conversation.id.toString();
        row.clientMessageId = ids.messageId().toString();
        row.attachmentId = ids.attachmentId().toString();
        row.createdAt = Instant.now().toString();
        AttachmentUploadUi state = new AttachmentUploadUi();
        state.video = mimeType != null && mimeType.startsWith("video/");
        activeAttachmentUploads.put(row.clientMessageId, state);
        chatRepository.recordAttachmentUpload(row, new ChatRepository.Callback<>() {
            @Override public void onSuccess(Void ignored) {
                if (activeAttachmentUploads.get(row.clientMessageId) != state || !isChatSessionCurrent(owner)) {
                    activeAttachmentUploads.remove(row.clientMessageId, state);
                    discardSource.run();
                    return;
                }
                if (source != null) loadUploadPreview(row, state, source, mimeType);
                start.accept(ids, new AttachmentTransfer.Callback() {
                    @Override public void onProgress(String status) { feedback.onProgress(status); }

                    @Override public void onBytesSent(long acknowledged, long total) {
                        if (activeAttachmentUploads.get(row.clientMessageId) != state) return;
                        state.percent = (int) Math.min(100, acknowledged * 100 / total);
                        if (conversationTimelineView != null) {
                            AttachmentProgress ring = conversationTimelineView.findViewWithTag("upload-progress:" + row.clientMessageId);
                            if (ring != null) ring.setPercent(state.percent);
                        }
                        feedback.onBytesSent(acknowledged, total);
                    }

                    @Override public void onSuccess(Models.WireMessage message) {
                        if (!isChatSessionCurrent(owner)) return;
                        if (state.preview != null) attachmentPreviews.put(ids.attachmentId(), state.preview);
                        chatRepository.acknowledgeAttachmentUpload(row, message, new ChatRepository.Callback<>() {
                            @Override public void onSuccess(Void ignored) { finish(); }
                            @Override public void onFailure(Exception error) { finish(); }
                            private void finish() {
                                activeAttachmentUploads.remove(row.clientMessageId);
                                if (isChatSessionCurrent(owner)) feedback.onSuccess(message);
                            }
                        });
                    }

                    @Override public void onFailure(String message) {
                        markInactive();
                        if (isChatSessionCurrent(owner)) feedback.onFailure(message);
                    }

                    @Override public void onFailure(ApiClient.ApiFailure failure) {
                        markInactive();
                        if (isChatSessionCurrent(owner)) feedback.onFailure(failure);
                    }

                    @Override public void onCancelled() {
                        markInactive();
                        if (isChatSessionCurrent(owner)) feedback.onCancelled();
                    }

                    private void markInactive() {
                        activeAttachmentUploads.remove(row.clientMessageId, state);
                        refreshAttachmentUploadRow(row);
                    }
                });
            }

            @Override public void onFailure(Exception error) {
                activeAttachmentUploads.remove(row.clientMessageId, state);
                discardSource.run();
                if (isChatSessionCurrent(owner)) feedback.onFailure("Gửi tệp không thành công.");
            }
        });
    }

    private void loadUploadPreview(AttachmentUploadEntity row, AttachmentUploadUi state, Uri source, String mimeType) {
        imagePreviewIo.execute(() -> {
            try {
                String type = mimeType == null ? getContentResolver().getType(source) : mimeType;
                if (type != null && !type.startsWith("video/")) return;
                AttachmentPreview thumbnail = null;
                try (MediaMetadataRetriever video = new MediaMetadataRetriever()) {
                    video.setDataSource(this, source);
                    thumbnail = readVideoPreview(video);
                } catch (Exception unavailable) {
                    if (type == null) return;
                }
                AttachmentPreview preview = thumbnail;
                runOnUiThread(() -> {
                    if (activeAttachmentUploads.get(row.clientMessageId) != state) return;
                    state.video = true;
                    state.preview = preview;
                    refreshAttachmentUploadRow(row);
                });
            } catch (RuntimeException unavailable) {
                // The attachment can still be sent when its preview is unavailable.
            }
        });
    }

    private void refreshAttachmentUploadRow(AttachmentUploadEntity row) {
        if (selectedConversation != null && row.conversationId.equals(selectedConversation.id.toString())
                && row.accountId.equals(currentAccountId())) renderConversationTimeline();
    }

    private void showAddChoice() {
        new AlertDialog.Builder(this)
                .setItems(new CharSequence[] {"Thêm bạn", "Thêm nhóm"}, (dialog, which) -> {
                    if (which == 0) {
                        dialog.dismiss();
                        if (globalSearchField != null) Ui.requestSoftKeyboard(this, globalSearchField);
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
                            && conversation.memberUserIds.contains(friend.userId)
                            && (conversation.latestSequence > 0 || !conversation.keySetupRequired)) {
                        showConversation(conversation);
                        return;
                    }
                }
                findExistingConversationOrOpenDraft(friend);
            }
        });
    }

    private void openDraftChatWithFriend(Models.Friend friend) {
        if (session == null || friend == null) return;
        UUID draftId = UUID.randomUUID();
        UUID ownerId = session.userId();
        String friendName = friend.displayName == null || friend.displayName.isBlank()
                ? (friend.handle == null || friend.handle.isBlank() ? "Bạn bè" : "@" + friend.handle)
                : friend.displayName;
        Map<UUID, String> names = new LinkedHashMap<>();
        names.put(friend.userId, friendName);
        pendingDirectConversationId = draftId;
        pendingDirectFriend = friend;
        pendingDirectCreationInProgress = false;
        Models.Conversation draft = new Models.Conversation(
                draftId, "DIRECT", friendName, ownerId, null, "ACTIVE", false, true,
                List.of(ownerId, friend.userId), names, 0, null);
        showConversation(draft);
    }

    private void findExistingConversationOrOpenDraft(Models.Friend friend) {
        if (!networkAvailable) {
            openDraftChatWithFriend(friend);
            return;
        }
        api.conversations(new ApiClient.Callback<>() {
            @Override
            public void onSuccess(List<Models.Conversation> conversations) {
                for (Models.Conversation conversation : conversations) {
                    if ("DIRECT".equals(conversation.type)
                            && conversation.memberUserIds.contains(friend.userId)
                            && (conversation.latestSequence > 0 || !conversation.keySetupRequired)) {
                        refreshConversationCache();
                        showConversation(conversation);
                        return;
                    }
                }
                openDraftChatWithFriend(friend);
            }

            @Override
            public void onFailure(ApiClient.ApiFailure failure) {
                if ("NO_NETWORK".equals(failure.code())) {
                    openDraftChatWithFriend(friend);
                    return;
                }
                showFailureToast(failure);
                handleAuthFailure(failure);
            }
        });
    }

    private void chooseGroupMembers() {
        Tab returnTab = currentHomeTab == null ? Tab.CHATS : currentHomeTab;
        String originScreen = currentScreenIdentity;
        observeCachedFriendsOnce(friends -> {
            if (originScreen == null || !originScreen.equals(currentScreenIdentity)) return;
            showGroupCreationScreen(friends, returnTab);
        });
    }

    private void chooseAdditionalGroupMembers(Models.Conversation conversation) {
        if (!isActiveGroupMember(conversation)) {
            showToast("Bạn không còn là thành viên nhóm.");
            return;
        }
        if (!conversation.keyReady) {
            showToast("Khóa nhóm chưa sẵn sàng. Hãy thử lại sau.");
            return;
        }
        if (groupAdditionRequestInFlight) {
            showToast("Đang thêm thành viên. Vui lòng đợi.");
            return;
        }
        String originScreen = currentScreenIdentity;
        observeCachedFriendsOnce(friends -> {
            if (originScreen == null || !originScreen.equals(currentScreenIdentity)
                    || selectedConversation == null || !conversation.id.equals(selectedConversation.id)) return;
            showGroupMemberAdditionScreen(conversation, friends);
        });
    }

    private List<Models.Friend> additionalGroupFriends(
            Models.Conversation conversation, List<Models.Friend> friends) {
        Set<UUID> existingMembers = new HashSet<>(conversation.memberUserIds);
        List<Models.Friend> available = new ArrayList<>();
        for (Models.Friend friend : acceptedFriends(friends)) {
            if (!existingMembers.contains(friend.userId)) available.add(friend);
        }
        return available;
    }

    private void leaveGroupMemberAdditionScreen() {
        if (!"group-add-members".equals(currentScreenIdentity)) return;
        if (groupAdditionRequestInFlight) {
            showToast("Đang thêm thành viên. Vui lòng đợi.");
            return;
        }
        if (pendingGroupMemberSearch != null) {
            mainHandler.removeCallbacks(pendingGroupMemberSearch);
            pendingGroupMemberSearch = null;
        }
        Models.Conversation conversation = groupAdditionReturnConversation;
        groupAdditionReturnConversation = null;
        if (conversation != null) showConversation(conversation);
        else showHome(Tab.CHATS, ScreenDirection.BACK);
    }

    private void showGroupMemberAdditionScreen(
            Models.Conversation conversation, List<Models.Friend> friends) {
        removeHomeDataObservers();
        removeGlobalSearchCacheObservers();
        removeConversationMessagesObserver();
        if (pendingGroupMemberSearch != null) {
            mainHandler.removeCallbacks(pendingGroupMemberSearch);
            pendingGroupMemberSearch = null;
        }
        groupAdditionReturnConversation = conversation;
        groupAdditionRequestInFlight = false;
        ScreenSwap swap = beginScreenSwap("group-add-members", ScreenDirection.FORWARD);
        authScreen = null;
        profileDestination = null;
        selectedConversation = null;
        globalSearchField = null;

        List<Models.Friend> availableFriends = new ArrayList<>(additionalGroupFriends(conversation, friends));
        Set<UUID> selectedMembers = new java.util.LinkedHashSet<>();
        UUID[] operationId = {null};
        String[] operationSelection = {null};
        int remainingSlots = Math.max(0, MAX_GROUP_MEMBERS - conversation.memberUserIds.size());

        LinearLayout page = Ui.column(this, 0);
        page.setBackgroundColor(getColor(R.color.surface));

        LinearLayout toolbar = Ui.row(this, 8);
        toolbar.setBackgroundResource(R.drawable.bg_chat_toolbar);
        toolbar.setPadding(Ui.dp(this, 8), Ui.dp(this, 8), Ui.dp(this, 16), Ui.dp(this, 8));
        ImageButton toolbarBack = new ImageButton(this);
        toolbarBack.setImageResource(R.drawable.ic_arrow_back);
        toolbarBack.setColorFilter(Color.WHITE);
        toolbarBack.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        toolbarBack.setBackgroundColor(Color.TRANSPARENT);
        toolbarBack.setContentDescription("Quay lại cuộc trò chuyện");
        toolbar.addView(toolbarBack, new LinearLayout.LayoutParams(Ui.dp(this, 48), Ui.dp(this, 48)));
        TextView title = Ui.titleSmall(this, "Thêm thành viên");
        title.setTextColor(Color.WHITE);
        title.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        title.setIncludeFontPadding(false);
        title.setMaxLines(1);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        toolbar.addView(title, new LinearLayout.LayoutParams(0, Ui.dp(this, 48), 1));
        page.addView(toolbar, Ui.matchWidthWrap());

        LinearLayout searchPanel = Ui.column(this, 0);
        searchPanel.setBackgroundColor(getColor(R.color.canvas));
        searchPanel.setPadding(Ui.dp(this, 16), Ui.dp(this, 12), Ui.dp(this, 16), Ui.dp(this, 12));
        EditText memberSearch = Ui.input(this, "Tìm bạn bè",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_FILTER);
        memberSearch.setSingleLine(true);
        memberSearch.setMinHeight(Ui.dp(this, 48));
        memberSearch.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        memberSearch.setContentDescription("Tìm trong danh sách bạn bè đã kết bạn");
        memberSearch.setBackgroundResource(R.drawable.bg_group_member_panel);
        memberSearch.setBackgroundTintList(null);
        android.graphics.drawable.Drawable searchIcon = getDrawable(R.drawable.ic_search).mutate();
        searchIcon.setTint(getColor(R.color.muted_ink));
        int searchIconSize = Ui.dp(this, 24);
        searchIcon.setBounds(0, 0, searchIconSize, searchIconSize);
        memberSearch.setCompoundDrawables(searchIcon, null, null, null);
        memberSearch.setCompoundDrawablePadding(Ui.dp(this, 12));
        searchPanel.addView(memberSearch, Ui.matchWidthWrap());
        page.addView(searchPanel, Ui.matchWidthWrap());

        View searchDivider = new View(this);
        searchDivider.setBackgroundColor(getColor(R.color.outline));
        page.addView(searchDivider, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 1)));

        android.widget.ScrollView friendScroll = new android.widget.ScrollView(this);
        hideScrollbars(friendScroll);
        friendScroll.setBackgroundColor(getColor(R.color.surface));
        friendScroll.setFillViewport(true);
        friendScroll.setClipToPadding(false);
        LinearLayout friendRows = Ui.column(this, 0);
        friendRows.setBackgroundColor(getColor(R.color.surface));
        friendScroll.addView(friendRows, new android.widget.ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        page.addView(friendScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        TextView emptyState = Ui.muted(this, "");
        emptyState.setTextSize(16);
        emptyState.setTextColor(getColor(R.color.muted_ink));
        emptyState.setGravity(Gravity.CENTER);
        emptyState.setPadding(Ui.dp(this, 20), Ui.dp(this, 20), Ui.dp(this, 20), Ui.dp(this, 20));
        emptyState.setMinHeight(Ui.dp(this, 64));

        View footerDivider = new View(this);
        footerDivider.setBackgroundColor(getColor(R.color.outline));
        page.addView(footerDivider, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 1)));
        LinearLayout footer = Ui.column(this, 8);
        footer.setBackgroundColor(getColor(R.color.surface));
        footer.setPadding(Ui.dp(this, 16), Ui.dp(this, 8), Ui.dp(this, 16), Ui.dp(this, 12));
        Button addMembers = Ui.primaryButton(this, "Thêm thành viên");
        addMembers.setEnabled(false);
        footer.addView(addMembers, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 48)));
        page.addView(footer, Ui.matchWidthWrap());

        String[] appliedQuery = {""};
        boolean[] loadingFriends = {false};
        Runnable[] renderFriends = {() -> { }};
        Runnable[] updateControls = {() -> { }};
        renderFriends[0] = () -> {
            if (!"group-add-members".equals(currentScreenIdentity)) return;
            if (pendingGroupMemberSearch != null) return;
            int previousScrollY = friendScroll.getScrollY();
            friendRows.removeAllViews();
            String query = appliedQuery[0].trim();
            if (loadingFriends[0]) {
                updateControls[0].run();
                return;
            }
            if (remainingSlots == 0 || availableFriends.isEmpty()) {
                if (!query.isEmpty() && remainingSlots > 0) {
                    updateControls[0].run();
                    return;
                }
                emptyState.setText(remainingSlots == 0 ? GROUP_LIMIT_MESSAGE
                        : !networkAvailable ? "Cần kết nối mạng để tải danh sách bạn bè."
                        : "Chưa có bạn bè đã kết bạn để thêm.");
                friendRows.addView(emptyState, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
                updateControls[0].run();
                return;
            }
            List<Models.Friend> matchingFriends = new ArrayList<>();
            for (Models.Friend friend : availableFriends) {
                if (query.isEmpty() || matchesGroupMemberSearch(friend, query)) matchingFriends.add(friend);
            }
            if (matchingFriends.isEmpty()) {
                updateControls[0].run();
                return;
            }
            for (int index = 0; index < matchingFriends.size(); index++) {
                Models.Friend friend = matchingFriends.get(index);
                boolean isSelected = selectedMembers.contains(friend.userId);
                LinearLayout row = groupCreationFriendRow(friend, isSelected);
                row.setContentDescription((isSelected ? "Đã chọn " : "Chọn ")
                        + groupMemberDisplayName(friend));
                row.setOnClickListener(view -> {
                    if (groupAdditionRequestInFlight) return;
                    if (selectedMembers.contains(friend.userId)) {
                        selectedMembers.remove(friend.userId);
                    } else if (selectedMembers.size() >= remainingSlots) {
                        showToast(GROUP_LIMIT_MESSAGE);
                        return;
                    } else {
                        selectedMembers.add(friend.userId);
                    }
                    renderFriends[0].run();
                });
                friendRows.addView(row, Ui.matchWidthWrap());
                if (index < matchingFriends.size() - 1) {
                    View divider = new View(this);
                    divider.setBackgroundColor(getColor(R.color.chat_divider));
                    friendRows.addView(divider, new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 1)));
                }
            }
            friendScroll.post(() -> friendScroll.scrollTo(0, previousScrollY));
            updateControls[0].run();
        };
        updateControls[0] = () -> {
            boolean enabled = !groupAdditionRequestInFlight;
            toolbarBack.setEnabled(enabled);
            memberSearch.setEnabled(enabled);
            addMembers.setEnabled(enabled && !selectedMembers.isEmpty());
            setGroupMemberRowsEnabled(friendRows, enabled);
        };

        toolbarBack.setOnClickListener(view -> leaveGroupMemberAdditionScreen());
        memberSearch.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence value, int start, int count, int after) { }

            @Override public void onTextChanged(CharSequence value, int start, int before, int count) {
                if (pendingGroupMemberSearch != null) mainHandler.removeCallbacks(pendingGroupMemberSearch);
                String query = value == null ? "" : value.toString().trim();
                friendRows.removeAllViews();
                pendingGroupMemberSearch = () -> {
                    pendingGroupMemberSearch = null;
                    if (!"group-add-members".equals(currentScreenIdentity)) return;
                    appliedQuery[0] = query;
                    renderFriends[0].run();
                };
                mainHandler.postDelayed(pendingGroupMemberSearch, GLOBAL_SEARCH_DEBOUNCE_MS);
            }

            @Override public void afterTextChanged(Editable value) { }
        });
        memberSearch.setOnEditorActionListener((view, actionId, event) -> {
            if (actionId != EditorInfo.IME_ACTION_SEARCH) return false;
            hideSoftKeyboard(memberSearch);
            return true;
        });

        String groupAccountId = currentAccountId();
        addMembers.setOnClickListener(view -> {
            if (groupAdditionRequestInFlight) return;
            if (!networkAvailable) {
                showToast("Cần kết nối mạng để thêm thành viên.");
                return;
            }
            if (!canAddGroupMembers(conversation) || identity == null || session == null
                    || groupMemberAdditionManager == null || groupAccountId == null
                    || !groupAccountId.equals(currentAccountId())) {
                showToast("Không thể thêm thành viên lúc này.");
                return;
            }
            List<UUID> members = new ArrayList<>();
            for (Models.Friend friend : availableFriends) {
                if (selectedMembers.contains(friend.userId)) members.add(friend.userId);
            }
            if (members.isEmpty()) {
                showToast("Chọn ít nhất một người bạn.");
                return;
            }
            members.sort((first, second) -> first.toString().compareTo(second.toString()));
            String selectionKey = members.toString();
            if (!selectionKey.equals(operationSelection[0])) {
                operationSelection[0] = selectionKey;
                operationId[0] = UUID.randomUUID();
            }
            if (pendingGroupMemberSearch != null) {
                mainHandler.removeCallbacks(pendingGroupMemberSearch);
                pendingGroupMemberSearch = null;
            }
            hideSoftKeyboard(memberSearch);
            groupAdditionRequestInFlight = true;
            updateControls[0].run();
            int additionScreenGeneration = screenTransitionGeneration;
            Session addingSession = session;
            DeviceIdentityManager.DeviceIdentity addingIdentity = identity;
            groupMemberAdditionManager.add(conversation, addingSession, addingIdentity, members, operationId[0],
                    new GroupMemberAdditionManager.Callback() {
                        private boolean isCurrentScreen() {
                            return !isFinishing() && !isDestroyed()
                                    && additionScreenGeneration == screenTransitionGeneration
                                    && "group-add-members".equals(currentScreenIdentity)
                                    && groupAccountId.equals(currentAccountId());
                        }

                        @Override public void onSuccess() {
                            runOnUiThread(() -> {
                                if (groupAccountId.equals(currentAccountId())) refreshConversationCache();
                                if (!isCurrentScreen()) return;
                                groupAdditionRequestInFlight = false;
                                groupAdditionReturnConversation = null;
                                List<UUID> updatedMemberIds = new ArrayList<>(conversation.memberUserIds);
                                Map<UUID, String> updatedMemberNames = new LinkedHashMap<>(conversation.memberDisplayNames);
                                for (Models.Friend friend : availableFriends) {
                                    if (selectedMembers.contains(friend.userId) && !updatedMemberIds.contains(friend.userId)) {
                                        updatedMemberIds.add(friend.userId);
                                        updatedMemberNames.put(friend.userId, groupMemberDisplayName(friend));
                                    }
                                }
                                Models.Conversation updated = new Models.Conversation(
                                        conversation.id, conversation.type, conversation.title, conversation.ownerUserId,
                                        conversation.keyId, conversation.status, conversation.keyReady,
                                        conversation.keySetupRequired, updatedMemberIds, updatedMemberNames,
                                        conversation.latestSequence, conversation.latestMessage, conversation.groupAvatarId);
                                showConversation(updated);
                                showToast("Đã thêm thành viên vào nhóm.");
                            });
                        }

                        @Override public void onFailure(ApiClient.ApiFailure failure) {
                            runOnUiThread(() -> {
                                if (!isCurrentScreen()) return;
                                groupAdditionRequestInFlight = false;
                                if ("GROUP_ADDITION_CHANGED".equals(failure.code())
                                        || "GROUP_MEMBER_ALREADY_PRESENT".equals(failure.code())
                                        || "GROUP_MEMBER_LIMIT_EXCEEDED".equals(failure.code())) {
                                    groupAdditionReturnConversation = null;
                                    refreshConversationCache();
                                    showHome(Tab.CHATS, ScreenDirection.BACK);
                                    showToast("GROUP_MEMBER_LIMIT_EXCEEDED".equals(failure.code())
                                            ? GROUP_LIMIT_MESSAGE : "Nhóm đã thay đổi. Hãy chọn lại thành viên.");
                                    return;
                                }
                                if ("GROUP_ADDITION_EXPIRED".equals(failure.code())
                                        || "GROUP_RECIPIENT_DEVICES_CHANGED".equals(failure.code())) {
                                    operationId[0] = null;
                                    operationSelection[0] = null;
                                }
                                updateControls[0].run();
                                showFailureToast(failure);
                                handleAuthFailure(failure);
                            });
                        }
                    });
        });

        root.addView(page, Ui.match());
        finishScreenSwap(swap);
        page.setFocusableInTouchMode(true);
        page.requestFocus();
        renderFriends[0].run();

        if (remainingSlots > 0 && availableFriends.isEmpty() && networkAvailable && groupAccountId != null) {
            loadingFriends[0] = true;
            renderFriends[0].run();
            int additionScreenGeneration = screenTransitionGeneration;
            api.friends(new ApiClient.Callback<>() {
                private boolean isCurrentScreen() {
                    return !isFinishing() && !isDestroyed()
                            && additionScreenGeneration == screenTransitionGeneration
                            && "group-add-members".equals(currentScreenIdentity)
                            && groupAccountId.equals(currentAccountId());
                }

                @Override public void onSuccess(List<Models.Friend> loadedFriends) {
                    if (!isCurrentScreen()) return;
                    availableFriends.clear();
                    availableFriends.addAll(additionalGroupFriends(conversation, loadedFriends));
                    loadingFriends[0] = false;
                    renderFriends[0].run();
                }

                @Override public void onFailure(ApiClient.ApiFailure failure) {
                    if (!isCurrentScreen()) return;
                    loadingFriends[0] = false;
                    renderFriends[0].run();
                    showFailureToast(failure);
                    handleAuthFailure(failure);
                }
            });
        }
    }

    private void leaveGroupCreationScreen() {
        if (!"group-creation".equals(currentScreenIdentity)) return;
        if (groupCreationRequestInFlight) {
            showToast("Đang tạo nhóm. Vui lòng đợi.");
            return;
        }
        if (pendingGroupMemberSearch != null) {
            mainHandler.removeCallbacks(pendingGroupMemberSearch);
            pendingGroupMemberSearch = null;
        }
        Tab destination = groupCreationReturnTab == null ? Tab.CHATS : groupCreationReturnTab;
        groupCreationReturnTab = null;
        showHome(destination, ScreenDirection.BACK);
    }

    private List<Models.Friend> acceptedFriends(List<Models.Friend> friends) {
        List<Models.Friend> accepted = new ArrayList<>();
        if (friends == null) return accepted;
        for (Models.Friend friend : friends) {
            if (friend != null && friend.userId != null && "ACCEPTED".equals(friend.status)) accepted.add(friend);
        }
        return accepted;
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

    private void showGroupCreationScreen(List<Models.Friend> friends, Tab returnTab) {
        removeHomeDataObservers();
        removeGlobalSearchCacheObservers();
        removeConversationMessagesObserver();
        if (pendingGroupMemberSearch != null) {
            mainHandler.removeCallbacks(pendingGroupMemberSearch);
            pendingGroupMemberSearch = null;
        }
        groupCreationReturnTab = returnTab;
        groupCreationRequestInFlight = false;
        ScreenSwap swap = beginScreenSwap("group-creation", ScreenDirection.FORWARD);
        authScreen = null;
        profileDestination = null;
        selectedConversation = null;
        globalSearchField = null;

        List<Models.Friend> availableFriends = new ArrayList<>(acceptedFriends(friends));
        java.util.Set<UUID> selectedMembers = new java.util.LinkedHashSet<>();
        String[] selectedAvatarId = {GroupAvatarCatalog.DEFAULT_ID};

        LinearLayout page = Ui.column(this, 0);
        page.setBackgroundColor(getColor(R.color.surface));

        LinearLayout toolbar = Ui.row(this, 8);
        toolbar.setBackgroundResource(R.drawable.bg_chat_toolbar);
        toolbar.setPadding(Ui.dp(this, 8), Ui.dp(this, 8), Ui.dp(this, 16), Ui.dp(this, 8));
        ImageButton toolbarBack = new ImageButton(this);
        toolbarBack.setImageResource(R.drawable.ic_arrow_back);
        toolbarBack.setColorFilter(Color.WHITE);
        toolbarBack.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        toolbarBack.setBackgroundColor(Color.TRANSPARENT);
        toolbarBack.setContentDescription("Quay lại");
        toolbar.addView(toolbarBack, new LinearLayout.LayoutParams(Ui.dp(this, 48), Ui.dp(this, 48)));

        LinearLayout toolbarLabels = Ui.column(this, 0);
        TextView screenTitle = Ui.titleSmall(this, "Tạo nhóm");
        screenTitle.setTextColor(Color.WHITE);
        screenTitle.setIncludeFontPadding(false);
        screenTitle.setMaxLines(1);
        screenTitle.setEllipsize(android.text.TextUtils.TruncateAt.END);
        toolbarLabels.addView(screenTitle, Ui.matchWidthWrap());
        toolbar.addView(toolbarLabels, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        page.addView(toolbar, Ui.matchWidthWrap());

        LinearLayout form = Ui.column(this, 0);
        form.setBackgroundColor(getColor(R.color.canvas));
        form.setPadding(Ui.dp(this, 16), Ui.dp(this, 12), Ui.dp(this, 16), Ui.dp(this, 12));

        LinearLayout groupIdentityRow = Ui.row(this, 12);
        groupIdentityRow.setGravity(Gravity.CENTER_VERTICAL);
        FrameLayout avatarControl = new FrameLayout(this);
        avatarControl.setContentDescription("Chọn avatar nhóm");
        ImageView groupAvatar = new ImageView(this);
        groupAvatar.setImageResource(GroupAvatarCatalog.drawableFor(selectedAvatarId[0]));
        groupAvatar.setScaleType(ImageView.ScaleType.FIT_CENTER);
        groupAvatar.setContentDescription("Avatar nhóm mặc định");
        avatarControl.addView(groupAvatar, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        groupIdentityRow.addView(avatarControl, new LinearLayout.LayoutParams(
                Ui.dp(this, 64), Ui.dp(this, 64)));

        EditText groupName = Ui.input(this, "Đặt tên nhóm", InputType.TYPE_CLASS_TEXT);
        groupName.setSingleLine(true);
        groupName.setMinHeight(Ui.dp(this, 48));
        groupName.setPadding(Ui.dp(this, 16), Ui.dp(this, 8), Ui.dp(this, 16), Ui.dp(this, 8));
        groupName.setBackgroundResource(R.drawable.bg_group_creation_title_input);
        groupName.setBackgroundTintList(null);
        LinearLayout.LayoutParams groupNameParams = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        groupNameParams.leftMargin = Ui.dp(this, 16);
        groupIdentityRow.addView(groupName, groupNameParams);
        form.addView(groupIdentityRow, Ui.matchWidthWrap());

        EditText memberSearch = Ui.input(this, "Tìm bạn bè",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_FILTER);
        memberSearch.setSingleLine(true);
        memberSearch.setMinHeight(Ui.dp(this, 48));
        memberSearch.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        memberSearch.setContentDescription("Tìm trong danh sách bạn bè đã kết bạn");
        memberSearch.setBackgroundResource(R.drawable.bg_group_member_panel);
        memberSearch.setBackgroundTintList(null);
        android.graphics.drawable.Drawable searchIcon = getDrawable(R.drawable.ic_search).mutate();
        searchIcon.setTint(getColor(R.color.muted_ink));
        int searchIconSize = Ui.dp(this, 24);
        searchIcon.setBounds(0, 0, searchIconSize, searchIconSize);
        memberSearch.setCompoundDrawables(searchIcon, null, null, null);
        memberSearch.setCompoundDrawablePadding(Ui.dp(this, 12));
        form.addView(memberSearch, Ui.marginTop(this, Ui.matchWidthWrap(), 12));
        page.addView(form, Ui.matchWidthWrap());
        View formDivider = new View(this);
        formDivider.setBackgroundColor(getColor(R.color.outline));
        page.addView(formDivider, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 1)));

        android.widget.ScrollView friendScroll = new android.widget.ScrollView(this);
        hideScrollbars(friendScroll);
        friendScroll.setBackgroundColor(getColor(R.color.surface));
        friendScroll.setFillViewport(true);
        friendScroll.setClipToPadding(false);
        LinearLayout friendRows = Ui.column(this, 0);
        friendRows.setBackgroundColor(getColor(R.color.surface));
        friendScroll.addView(friendRows, new android.widget.ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams friendScrollParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1);
        page.addView(friendScroll, friendScrollParams);

        LinearLayout emptyFriendsState = Ui.column(this, 0);
        emptyFriendsState.setGravity(Gravity.CENTER);
        emptyFriendsState.setPadding(Ui.dp(this, 20), Ui.dp(this, 20), Ui.dp(this, 20), Ui.dp(this, 20));
        ImageView emptyFriendsIcon = new ImageView(this);
        emptyFriendsIcon.setImageResource(R.drawable.ic_empty_friends);
        emptyFriendsIcon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        emptyFriendsIcon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        emptyFriendsState.addView(emptyFriendsIcon, new LinearLayout.LayoutParams(
                Ui.dp(this, 128), Ui.dp(this, 128)));
        TextView emptyFriendsDescription = Ui.body(this, "Hiện chưa có bạn bè");
        emptyFriendsDescription.setTextColor(getColor(R.color.muted_ink));
        emptyFriendsDescription.setGravity(Gravity.CENTER);
        emptyFriendsState.addView(emptyFriendsDescription, Ui.marginTop(this, Ui.matchWidthWrap(), 0));

        View footerDivider = new View(this);
        footerDivider.setBackgroundColor(getColor(R.color.outline));
        page.addView(footerDivider, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 1)));
        LinearLayout footer = Ui.row(this, 0);
        footer.setBackgroundColor(getColor(R.color.surface));
        footer.setPadding(Ui.dp(this, 16), Ui.dp(this, 12), Ui.dp(this, 16), Ui.dp(this, 12));
        Button createGroup = Ui.primaryButton(this, "Tạo nhóm");
        LinearLayout.LayoutParams createButtonParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 48));
        footer.addView(createGroup, createButtonParams);
        page.addView(footer, Ui.matchWidthWrap());

        String[] appliedQuery = {""};
        Runnable[] renderFriends = {() -> { }};
        renderFriends[0] = () -> {
            if (!"group-creation".equals(currentScreenIdentity)) return;
            if (pendingGroupMemberSearch != null) return;
            int previousScrollY = friendScroll.getScrollY();
            friendRows.removeAllViews();
            String query = appliedQuery[0];
            if (availableFriends.isEmpty()) {
                if (query.isEmpty()) {
                    friendRows.addView(emptyFriendsState, new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
                }
                return;
            }
            List<Models.Friend> matchingFriends = new ArrayList<>();
            for (Models.Friend friend : availableFriends) {
                if (query.isEmpty() || matchesGroupMemberSearch(friend, query)) {
                    matchingFriends.add(friend);
                }
            }
            for (int index = 0; index < matchingFriends.size(); index++) {
                Models.Friend friend = matchingFriends.get(index);
                boolean isSelected = selectedMembers.contains(friend.userId);
                LinearLayout row = groupCreationFriendRow(friend, isSelected);
                row.setContentDescription((isSelected ? "Đã chọn " : "Chọn ")
                        + groupMemberDisplayName(friend));
                row.setOnClickListener(view -> {
                    if (selectedMembers.contains(friend.userId)) {
                        selectedMembers.remove(friend.userId);
                    } else if (selectedMembers.size() >= MAX_GROUP_INVITEES) {
                        showToast(GROUP_LIMIT_MESSAGE);
                        return;
                    } else {
                        selectedMembers.add(friend.userId);
                    }
                    renderFriends[0].run();
                });
                friendRows.addView(row, Ui.matchWidthWrap());
                if (index < matchingFriends.size() - 1) {
                    View divider = new View(this);
                    divider.setBackgroundColor(getColor(R.color.chat_divider));
                    LinearLayout.LayoutParams dividerParams = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 1));
                    friendRows.addView(divider, dividerParams);
                }
            }
            friendScroll.post(() -> friendScroll.scrollTo(0, previousScrollY));
        };

        Runnable openAvatarPicker = () -> showGroupAvatarPickerDialog(groupAvatar, selectedAvatarId);
        avatarControl.setClickable(true);
        avatarControl.setOnClickListener(view -> openAvatarPicker.run());

        memberSearch.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence value, int start, int count, int after) { }

            @Override public void onTextChanged(CharSequence value, int start, int before, int count) {
                if (pendingGroupMemberSearch != null) {
                    mainHandler.removeCallbacks(pendingGroupMemberSearch);
                }
                String query = value.toString().trim();
                friendRows.removeAllViews();
                pendingGroupMemberSearch = () -> {
                    pendingGroupMemberSearch = null;
                    if (!"group-creation".equals(currentScreenIdentity)) return;
                    appliedQuery[0] = query;
                    friendScroll.scrollTo(0, 0);
                    renderFriends[0].run();
                };
                mainHandler.postDelayed(pendingGroupMemberSearch, GLOBAL_SEARCH_DEBOUNCE_MS);
            }

            @Override public void afterTextChanged(Editable value) { }
        });
        memberSearch.setOnEditorActionListener((view, actionId, event) -> {
            if (actionId != EditorInfo.IME_ACTION_SEARCH) return false;
            hideSoftKeyboard(memberSearch);
            return true;
        });

        toolbarBack.setOnClickListener(view -> leaveGroupCreationScreen());
        createGroup.setOnClickListener(view -> {
            String groupTitle = groupName.getText().toString().trim();
            if (groupTitle.isEmpty()) {
                showToast("Nhập tên nhóm.");
                return;
            }
            if (selectedMembers.isEmpty()) {
                showToast("Chọn ít nhất một thành viên.");
                return;
            }
            if (selectedMembers.size() > MAX_GROUP_INVITEES) {
                showToast(GROUP_LIMIT_MESSAGE);
                return;
            }
            List<UUID> members = new ArrayList<>();
            for (Models.Friend friend : availableFriends) {
                if (selectedMembers.contains(friend.userId)) members.add(friend.userId);
            }
            if (members.isEmpty()) {
                showToast("Danh sách bạn bè chưa sẵn sàng. Hãy tải lại danh sách.");
                return;
            }
            if (pendingGroupMemberSearch != null) {
                mainHandler.removeCallbacks(pendingGroupMemberSearch);
                pendingGroupMemberSearch = null;
            }
            groupCreationRequestInFlight = true;
            toolbarBack.setEnabled(false);
            createGroup.setEnabled(false);
            groupName.setEnabled(false);
            memberSearch.setEnabled(false);
            avatarControl.setEnabled(false);
            setGroupMemberRowsEnabled(friendRows, false);
            api.createConversation("GROUP", groupTitle, members, selectedAvatarId[0], new ApiClient.Callback<>() {
                @Override public void onSuccess(Models.Conversation conversation) {
                    Session creatorSession = session;
                    DeviceIdentityManager.DeviceIdentity creatorIdentity = identity;
                    if (creatorSession == null || creatorIdentity == null) {
                        finishGroupCreationWithPendingKey();
                        return;
                    }
                    conversationKeys.ensureCurrent(conversation, creatorSession.userId(), creatorIdentity,
                            new ApiClient.Callback<>() {
                                @Override public void onSuccess(ConversationKeyManager.WriteKey key) {
                                    key.close();
                                    runOnUiThread(() -> {
                                        groupCreationRequestInFlight = false;
                                        refreshConversationCache();
                                        if (!"group-creation".equals(currentScreenIdentity)) return;
                                        groupCreationReturnTab = null;
                                        chatFilter = ChatFilter.GROUP;
                                        showHome(Tab.CHATS);
                                        showToast("Đã tạo nhóm và thiết lập khóa.");
                                    });
                                }

                                @Override public void onFailure(ApiClient.ApiFailure failure) {
                                    runOnUiThread(() -> {
                                        if (!creatorSession.userId().equals(session == null ? null : session.userId())) return;
                                        finishGroupCreationWithPendingKey();
                                        handleAuthFailure(failure);
                                    });
                                }
                            });
                }

                @Override public void onFailure(ApiClient.ApiFailure failure) {
                    groupCreationRequestInFlight = false;
                    if ("group-creation".equals(currentScreenIdentity)) {
                        toolbarBack.setEnabled(true);
                        createGroup.setEnabled(true);
                        groupName.setEnabled(true);
                        memberSearch.setEnabled(true);
                        avatarControl.setEnabled(true);
                        setGroupMemberRowsEnabled(friendRows, true);
                    }
                    showFailureToast(failure);
                    handleAuthFailure(failure);
                }
            });
        });

        root.addView(page, Ui.match());
        finishScreenSwap(swap);
        page.setFocusableInTouchMode(true);
        page.requestFocus();
        renderFriends[0].run();
        String groupAccountId = currentAccountId();
        if (availableFriends.isEmpty() && networkAvailable && groupAccountId != null) {
            int groupScreenGeneration = screenTransitionGeneration;
            emptyFriendsIcon.setVisibility(View.GONE);
            emptyFriendsDescription.setVisibility(View.GONE);
            api.friends(new ApiClient.Callback<>() {
                private boolean isCurrentScreen() {
                    return !isFinishing() && !isDestroyed()
                            && groupScreenGeneration == screenTransitionGeneration
                            && "group-creation".equals(currentScreenIdentity)
                            && groupAccountId.equals(currentAccountId());
                }

                @Override public void onSuccess(List<Models.Friend> loadedFriends) {
                    if (!isCurrentScreen()) return;
                    availableFriends.clear();
                    availableFriends.addAll(acceptedFriends(loadedFriends));
                    emptyFriendsIcon.setVisibility(View.VISIBLE);
                    emptyFriendsDescription.setVisibility(View.VISIBLE);
                    renderFriends[0].run();
                }

                @Override public void onFailure(ApiClient.ApiFailure failure) {
                    if (!isCurrentScreen()) return;
                    emptyFriendsIcon.setVisibility(View.VISIBLE);
                    emptyFriendsDescription.setVisibility(View.VISIBLE);
                    showFailureToast(failure);
                    handleAuthFailure(failure);
                }
            });
        }
    }

    private LinearLayout groupCreationFriendRow(Models.Friend friend, boolean selected) {
        String displayName = groupMemberDisplayName(friend);
        HomeListAvatar avatar = homeListAvatar(displayName);
        bindPeerAvatar(avatar, friend.userId, displayName);
        avatar.setContentDescription("Ảnh đại diện " + displayName);
        return recipientChoiceRow(displayName, avatar, selected);
    }

    private LinearLayout recipientChoiceRow(String displayName, HomeListAvatar avatar, boolean selected) {
        LinearLayout row = Ui.row(this, 0);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackgroundColor(getColor(R.color.surface));
        row.setPadding(Ui.dp(this, 16), Ui.dp(this, 8), Ui.dp(this, 16), Ui.dp(this, 8));
        row.setMinimumHeight(Ui.dp(this, 80));
        android.util.TypedValue selectableBackground = new android.util.TypedValue();
        if (getTheme().resolveAttribute(android.R.attr.selectableItemBackground, selectableBackground, true)) {
            row.setBackgroundResource(selectableBackground.resourceId);
        }

        LinearLayout.LayoutParams avatarParams = new LinearLayout.LayoutParams(
                Ui.dp(this, 64), Ui.dp(this, 64));
        avatarParams.rightMargin = Ui.dp(this, 16);
        row.addView(avatar, avatarParams);

        TextView name = Ui.titleSmall(this, displayName);
        name.setTextSize(16);
        name.setMaxLines(1);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        row.addView(name, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        FrameLayout selectionIndicator = new FrameLayout(this);
        selectionIndicator.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        selectionIndicator.setFocusable(false);
        selectionIndicator.setClickable(false);
        android.graphics.drawable.GradientDrawable indicatorBackground =
                new android.graphics.drawable.GradientDrawable();
        indicatorBackground.setShape(android.graphics.drawable.GradientDrawable.OVAL);
        indicatorBackground.setColor(getColor(selected ? R.color.primary : R.color.surface));
        indicatorBackground.setStroke(Ui.dp(this, 1), getColor(
                selected ? R.color.primary : R.color.outline));
        selectionIndicator.setBackground(indicatorBackground);
        if (selected) {
            ImageView checkmark = new ImageView(this);
            checkmark.setImageResource(R.drawable.ic_group_member_selected_check);
            checkmark.setScaleType(ImageView.ScaleType.FIT_CENTER);
            selectionIndicator.addView(checkmark, new FrameLayout.LayoutParams(
                    Ui.dp(this, 16), Ui.dp(this, 16), Gravity.CENTER));
        }
        row.addView(selectionIndicator, new LinearLayout.LayoutParams(
                Ui.dp(this, 24), Ui.dp(this, 24)));
        return row;
    }

    private void showGroupAvatarPickerDialog(ImageView preview, String[] selectedAvatarId) {
        LinearLayout grid = Ui.column(this, 0);
        grid.setGravity(Gravity.CENTER_HORIZONTAL);
        int columnCount = 5;
        grid.setPadding(Ui.dp(this, 8), Ui.dp(this, 8), Ui.dp(this, 8), Ui.dp(this, 8));
        int selectedIndex = GroupAvatarCatalog.indexOf(selectedAvatarId[0]);
        int rowCount = (GroupAvatarCatalog.size() + columnCount - 1) / columnCount;
        for (int rowIndex = 0; rowIndex < rowCount; rowIndex++) {
            LinearLayout row = Ui.row(this, 0);
            row.setGravity(Gravity.CENTER_VERTICAL);
            grid.addView(row, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(this, 64)));
        }
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("Chọn avatar nhóm")
                .setView(grid)
                .setNegativeButton("Đóng", null)
                .create();

        for (int index = 0; index < GroupAvatarCatalog.size(); index++) {
            int avatarIndex = index;
            boolean isSelected = index == selectedIndex;
            FrameLayout tile = new FrameLayout(this);
            tile.setContentDescription((isSelected ? "Avatar nhóm đang chọn: " : "Chọn avatar nhóm: ")
                    + GroupAvatarCatalog.labelAt(index));
            tile.setFocusable(true);
            tile.setClickable(true);
            android.util.TypedValue selectableBackground = new android.util.TypedValue();
            if (getTheme().resolveAttribute(android.R.attr.selectableItemBackground, selectableBackground, true)) {
                tile.setBackgroundResource(selectableBackground.resourceId);
            }
            ImageView avatar = new ImageView(this);
            avatar.setImageResource(GroupAvatarCatalog.drawableAt(index));
            avatar.setScaleType(ImageView.ScaleType.FIT_CENTER);
            tile.addView(avatar, new FrameLayout.LayoutParams(Ui.dp(this, 48), Ui.dp(this, 48), Gravity.CENTER));
            if (isSelected) {
                View selectedRing = new View(this);
                selectedRing.setBackgroundResource(R.drawable.bg_group_avatar_selected_ring);
                selectedRing.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                tile.addView(selectedRing, new FrameLayout.LayoutParams(
                        Ui.dp(this, 52), Ui.dp(this, 52), Gravity.CENTER));
            }
            tile.setOnClickListener(view -> {
                selectedAvatarId[0] = GroupAvatarCatalog.idAt(avatarIndex);
                preview.setImageResource(GroupAvatarCatalog.drawableFor(selectedAvatarId[0]));
                preview.setContentDescription("Avatar nhóm: " + GroupAvatarCatalog.labelAt(avatarIndex));
                dialog.dismiss();
            });
            LinearLayout row = (LinearLayout) grid.getChildAt(index / columnCount);
            row.addView(tile, new LinearLayout.LayoutParams(Ui.dp(this, 64), Ui.dp(this, 64)));
        }
        dialog.show();
    }

    private void showGroupSetupDialog(List<Models.Friend> friends, String initialTitle, String initialAvatarId) {
        showGroupSetupDialog(friends, initialTitle, initialAvatarId, new java.util.LinkedHashSet<>());
    }

    private void showGroupSetupDialog(
            List<Models.Friend> friends, String initialTitle, String initialAvatarId,
            java.util.Set<UUID> selectedMembers) {
        LinearLayout form = Ui.column(this, 10);
        int padding = Ui.dp(this, 20);
        form.setPadding(padding, 0, padding, Ui.dp(this, 8));
        EditText title = Ui.input(this, "Nhập tên nhóm", InputType.TYPE_CLASS_TEXT);
        title.setText(initialTitle == null ? "" : initialTitle);
        title.setMinHeight(Ui.dp(this, 48));
        title.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        title.setPadding(Ui.dp(this, 16), Ui.dp(this, 8), Ui.dp(this, 16), Ui.dp(this, 8));
        title.setBackgroundResource(R.drawable.bg_group_title_input);
        title.setBackgroundTintList(null);
        LinearLayout.LayoutParams titleParams = Ui.matchWidthWrap();
        titleParams.topMargin = Ui.dp(this, 8);
        form.addView(title, titleParams);

        int[] avatarIndex = {GroupAvatarCatalog.indexOf(initialAvatarId)};
        ImageView preview = new ImageView(this);
        preview.setScaleType(ImageView.ScaleType.FIT_CENTER);
        preview.setFocusable(true);
        preview.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        Runnable renderAvatar = () -> {
            preview.setImageResource(GroupAvatarCatalog.drawableAt(avatarIndex[0]));
            preview.setContentDescription("Avatar nhóm: " + GroupAvatarCatalog.labelAt(avatarIndex[0]));
        };

        LinearLayout avatarPicker = Ui.row(this, 10);
        avatarPicker.setGravity(Gravity.CENTER);
        Button previousAvatar = Ui.textButton(this, "<");
        previousAvatar.setTextSize(32);
        previousAvatar.setTypeface(android.graphics.Typeface.create(
                "sans-serif", android.graphics.Typeface.BOLD));
        previousAvatar.setTextColor(getColor(R.color.muted_ink));
        previousAvatar.setPadding(0, 0, 0, 0);
        previousAvatar.setContentDescription("Xem avatar trước");
        avatarPicker.addView(previousAvatar, new LinearLayout.LayoutParams(Ui.dp(this, 48), Ui.dp(this, 48)));
        avatarPicker.addView(preview, new LinearLayout.LayoutParams(Ui.dp(this, 128), Ui.dp(this, 128)));
        Button nextAvatar = Ui.textButton(this, ">");
        nextAvatar.setTextSize(32);
        nextAvatar.setTypeface(android.graphics.Typeface.create(
                "sans-serif", android.graphics.Typeface.BOLD));
        nextAvatar.setTextColor(getColor(R.color.muted_ink));
        nextAvatar.setPadding(0, 0, 0, 0);
        nextAvatar.setContentDescription("Xem avatar tiếp theo");
        avatarPicker.addView(nextAvatar, new LinearLayout.LayoutParams(Ui.dp(this, 48), Ui.dp(this, 48)));
        LinearLayout.LayoutParams avatarPickerParams = Ui.matchWidthWrap();
        avatarPickerParams.topMargin = Ui.dp(this, 8);
        form.addView(avatarPicker, avatarPickerParams);
        renderAvatar.run();

        previousAvatar.setOnClickListener(view -> {
            avatarIndex[0] = Math.floorMod(avatarIndex[0] - 1, GroupAvatarCatalog.size());
            renderAvatar.run();
        });
        nextAvatar.setOnClickListener(view -> {
            avatarIndex[0] = (avatarIndex[0] + 1) % GroupAvatarCatalog.size();
            renderAvatar.run();
        });
        float[] swipeStartX = {0};
        preview.setOnTouchListener((view, event) -> {
            switch (event.getActionMasked()) {
                case android.view.MotionEvent.ACTION_DOWN -> {
                    swipeStartX[0] = event.getX();
                    return true;
                }
                case android.view.MotionEvent.ACTION_UP -> {
                    float distance = event.getX() - swipeStartX[0];
                    if (Math.abs(distance) >= Ui.dp(this, 32)) {
                        avatarIndex[0] = Math.floorMod(avatarIndex[0] + (distance < 0 ? 1 : -1),
                                GroupAvatarCatalog.size());
                        renderAvatar.run();
                    }
                    return true;
                }
                case android.view.MotionEvent.ACTION_CANCEL -> { return true; }
                default -> { return true; }
            }
        });

        android.widget.ScrollView formScroll = new android.widget.ScrollView(this);
        formScroll.setFillViewport(false);
        formScroll.addView(form, new android.widget.ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("Tạo nhóm")
                .setView(formScroll)
                .setNegativeButton("Huỷ", null)
                .setPositiveButton("Tiếp tục", null)
                .create();
        dialog.setOnShowListener(ignored -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            String groupTitle = title.getText().toString().trim();
            if (groupTitle.isEmpty()) {
                showToast("Nhập tên nhóm để tiếp tục.");
                return;
            }
            dialog.dismiss();
            showGroupMemberDialog(friends, groupTitle, GroupAvatarCatalog.idAt(avatarIndex[0]), selectedMembers);
        }));
        dialog.show();
    }

    private void showGroupMemberDialog(
            List<Models.Friend> friends, String groupTitle, String groupAvatarId, java.util.Set<UUID> selectedMembers) {
        List<Models.Friend> availableFriends = new ArrayList<>(acceptedFriends(friends));
        LinearLayout content = Ui.column(this, 10);
        int padding = Ui.dp(this, 20);
        content.setPadding(padding, 0, padding, Ui.dp(this, 8));

        LinearLayout groupSummary = Ui.row(this, 10);
        groupSummary.setGravity(Gravity.CENTER_VERTICAL);
        groupSummary.setPadding(0, Ui.dp(this, 8), 0, Ui.dp(this, 8));
        ImageView groupAvatar = new ImageView(this);
        groupAvatar.setImageResource(GroupAvatarCatalog.drawableFor(groupAvatarId));
        groupAvatar.setScaleType(ImageView.ScaleType.FIT_CENTER);
        groupAvatar.setContentDescription("Avatar nhóm " + groupTitle);
        groupSummary.addView(groupAvatar, new LinearLayout.LayoutParams(Ui.dp(this, 48), Ui.dp(this, 48)));
        TextView groupName = Ui.titleSmall(this, groupTitle);
        groupName.setMaxLines(1);
        groupName.setEllipsize(android.text.TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams groupNameParams = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        groupNameParams.leftMargin = Ui.dp(this, 12);
        groupSummary.addView(groupName, groupNameParams);
        content.addView(groupSummary, Ui.matchWidthWrap());

        EditText memberSearch = Ui.input(this, "Tìm bạn bè",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_FILTER);
        memberSearch.setBackgroundResource(R.drawable.bg_group_member_panel);
        memberSearch.setBackgroundTintList(null);
        memberSearch.setSingleLine(true);
        memberSearch.setMinHeight(Ui.dp(this, 48));
        memberSearch.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        memberSearch.setContentDescription("Tìm trong danh sách bạn bè đã kết bạn");
        android.graphics.drawable.Drawable memberSearchIcon = getDrawable(R.drawable.ic_search).mutate();
        memberSearchIcon.setTint(getColor(R.color.muted_ink));
        int memberSearchIconSize = Ui.dp(this, 24);
        memberSearchIcon.setBounds(0, 0, memberSearchIconSize, memberSearchIconSize);
        memberSearch.setCompoundDrawables(memberSearchIcon, null, null, null);
        memberSearch.setCompoundDrawablePadding(Ui.dp(this, 8));
        content.addView(memberSearch, Ui.matchWidthWrap());

        android.widget.ScrollView selectedMemberScroll = new android.widget.ScrollView(this);
        selectedMemberScroll.setBackgroundResource(R.drawable.bg_group_member_panel);
        selectedMemberScroll.setBackgroundTintList(null);
        selectedMemberScroll.setVerticalScrollBarEnabled(true);
        selectedMemberScroll.setScrollbarFadingEnabled(false);
        LinearLayout selectedMemberRows = Ui.column(this, 0);
        selectedMemberScroll.addView(selectedMemberRows, new android.widget.ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams selectedScrollParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 4 * 56));
        selectedScrollParams.topMargin = Ui.dp(this, 8);
        selectedMemberScroll.setLayoutParams(selectedScrollParams);
        selectedMemberScroll.setVisibility(View.VISIBLE);
        content.addView(selectedMemberScroll, selectedScrollParams);

        LinearLayout loadFriendsState = Ui.column(this, 0);
        loadFriendsState.setVisibility(availableFriends.isEmpty() ? View.VISIBLE : View.GONE);
        loadFriendsState.addView(Ui.muted(this,
                "Chưa có bạn bè đã chấp nhận được lưu trên thiết bị."), Ui.matchWidthWrap());
        Button loadFriends = Ui.secondaryButton(this, "Tải danh sách bạn bè");
        loadFriendsState.addView(loadFriends, Ui.marginTop(this, Ui.matchWidthWrap(), 8));
        content.addView(loadFriendsState, Ui.marginTop(this, Ui.matchWidthWrap(), 8));

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("Thêm thành viên")
                .setView(content)
                .setNegativeButton("Quay lại", null)
                .setPositiveButton("Tạo nhóm", null)
                .create();

        List<Models.Friend> searchCandidates = new ArrayList<>();
        android.widget.BaseAdapter searchAdapter = new android.widget.BaseAdapter() {
            @Override public int getCount() { return searchCandidates.size(); }
            @Override public Models.Friend getItem(int position) { return searchCandidates.get(position); }
            @Override public long getItemId(int position) { return position; }
            @Override public View getView(int position, View convertView, ViewGroup parent) {
                Models.Friend friend = getItem(position);
                LinearLayout row = groupMemberDisplayRow(friend);
                row.setContentDescription("Thêm " + groupMemberDisplayName(friend));
                return row;
            }
        };
        android.widget.ListPopupWindow searchSuggestions = new android.widget.ListPopupWindow(this);
        searchSuggestions.setAnchorView(memberSearch);
        searchSuggestions.setAdapter(searchAdapter);
        searchSuggestions.setModal(false);
        searchSuggestions.setInputMethodMode(android.widget.PopupWindow.INPUT_METHOD_NEEDED);
        searchSuggestions.setVerticalOffset(Ui.dp(this, 4));
        android.graphics.drawable.GradientDrawable suggestionsBackground =
                new android.graphics.drawable.GradientDrawable();
        suggestionsBackground.setColor(getColor(R.color.surface));
        suggestionsBackground.setCornerRadius(Ui.dp(this, 8));
        suggestionsBackground.setStroke(Ui.dp(this, 1), getColor(R.color.outline));
        searchSuggestions.setBackgroundDrawable(suggestionsBackground);

        String[] activeSearchQuery = {""};
        int[] suggestionRefreshGeneration = {0};
        Runnable[] pendingSearch = {null};
        Runnable[] refreshSearchSuggestions = {() -> { }};
        Runnable[] renderSelectedMembers = {() -> { }};
        renderSelectedMembers[0] = () -> {
            selectedMemberRows.removeAllViews();
            for (Models.Friend friend : availableFriends) {
                if (!selectedMembers.contains(friend.userId)) continue;
                String displayName = groupMemberDisplayName(friend);
                LinearLayout row = groupMemberDisplayRow(friend);
                row.setContentDescription("Bỏ chọn " + displayName);
                row.setOnClickListener(view -> {
                    selectedMembers.remove(friend.userId);
                    renderSelectedMembers[0].run();
                    refreshSearchSuggestions[0].run();
                    showToast("Đã bỏ chọn " + displayName + ".");
                });
                selectedMemberRows.addView(row, Ui.matchWidthWrap());
            }
            selectedMemberScroll.setLayoutParams(selectedScrollParams);
            selectedMemberScroll.setVisibility(View.VISIBLE);
        };

        refreshSearchSuggestions[0] = () -> {
            int refreshGeneration = ++suggestionRefreshGeneration[0];
            String query = activeSearchQuery[0].trim();
            searchCandidates.clear();
            if (query.isEmpty()) {
                searchAdapter.notifyDataSetChanged();
                if (searchSuggestions.isShowing()) searchSuggestions.dismiss();
                return;
            }
            for (Models.Friend friend : availableFriends) {
                if (!selectedMembers.contains(friend.userId) && matchesGroupMemberSearch(friend, query)) {
                    searchCandidates.add(friend);
                }
            }
            searchAdapter.notifyDataSetChanged();
            if (searchCandidates.isEmpty()) {
                if (searchSuggestions.isShowing()) searchSuggestions.dismiss();
                return;
            }
            memberSearch.post(() -> {
                if (refreshGeneration != suggestionRefreshGeneration[0]
                        || !dialog.isShowing() || !memberSearch.isEnabled()
                        || !query.equals(activeSearchQuery[0].trim()) || searchCandidates.isEmpty()) return;
                searchSuggestions.setWidth(memberSearch.getWidth());
                searchSuggestions.setHeight(Ui.dp(this, Math.min(4, searchCandidates.size()) * 56));
                searchSuggestions.show();
                android.widget.ListView popupList = searchSuggestions.getListView();
                if (popupList != null) {
                    popupList.setVerticalScrollBarEnabled(true);
                    popupList.setScrollbarFadingEnabled(false);
                    popupList.setDividerHeight(0);
                }
            });
        };

        searchSuggestions.setOnItemClickListener((parent, view, position, id) -> {
            if (position < 0 || position >= searchCandidates.size()) return;
            Models.Friend friend = searchCandidates.get(position);
            if (!selectedMembers.contains(friend.userId) && selectedMembers.size() >= MAX_GROUP_INVITEES) {
                showToast(GROUP_LIMIT_MESSAGE);
                return;
            }
            selectedMembers.add(friend.userId);
            renderSelectedMembers[0].run();
            refreshSearchSuggestions[0].run();
        });

        memberSearch.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence value, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence value, int start, int before, int count) {
                activeSearchQuery[0] = value.toString().trim();
                loadFriendsState.setVisibility(activeSearchQuery[0].isEmpty() && availableFriends.isEmpty()
                        ? View.VISIBLE : View.GONE);
                if (pendingSearch[0] != null) mainHandler.removeCallbacks(pendingSearch[0]);
                searchCandidates.clear();
                searchAdapter.notifyDataSetChanged();
                if (searchSuggestions.isShowing()) searchSuggestions.dismiss();
                if (activeSearchQuery[0].isEmpty()) {
                    pendingSearch[0] = null;
                    refreshSearchSuggestions[0].run();
                    return;
                }
                pendingSearch[0] = () -> {
                    pendingSearch[0] = null;
                    if (dialog.isShowing()) refreshSearchSuggestions[0].run();
                };
                mainHandler.postDelayed(pendingSearch[0], GLOBAL_SEARCH_DEBOUNCE_MS);
            }
            @Override public void afterTextChanged(Editable value) { }
        });
        memberSearch.setOnEditorActionListener((view, actionId, event) -> {
            if (actionId != EditorInfo.IME_ACTION_SEARCH) return false;
            hideSoftKeyboard(memberSearch);
            return true;
        });
        renderSelectedMembers[0].run();

        dialog.setOnDismissListener(ignored -> {
            if (pendingSearch[0] != null) mainHandler.removeCallbacks(pendingSearch[0]);
            pendingSearch[0] = null;
            searchSuggestions.dismiss();
        });
        dialog.setOnShowListener(ignored -> {
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener(view -> {
                dialog.dismiss();
                showGroupSetupDialog(availableFriends, groupTitle, groupAvatarId, selectedMembers);
            });
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
                List<UUID> members = new ArrayList<>();
                for (Models.Friend friend : availableFriends) {
                    if (selectedMembers.contains(friend.userId)) members.add(friend.userId);
                }
                if (members.isEmpty()) {
                    showToast("Chọn ít nhất một thành viên.");
                    return;
                }
                if (members.size() > MAX_GROUP_INVITEES) {
                    showToast(GROUP_LIMIT_MESSAGE);
                    return;
                }
                Button create = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
                create.setEnabled(false);
                dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setEnabled(false);
                dialog.setCancelable(false);
                dialog.setCanceledOnTouchOutside(false);
                searchSuggestions.dismiss();
                memberSearch.setEnabled(false);
                setGroupMemberRowsEnabled(selectedMemberRows, false);
                api.createConversation("GROUP", groupTitle, members, groupAvatarId, new ApiClient.Callback<>() {
                    @Override public void onSuccess(Models.Conversation conversation) {
                        dialog.dismiss();
                        Session creatorSession = session;
                        DeviceIdentityManager.DeviceIdentity creatorIdentity = identity;
                        if (creatorSession == null || creatorIdentity == null) {
                            finishGroupCreationWithPendingKey();
                            return;
                        }
                        conversationKeys.ensureCurrent(conversation, creatorSession.userId(), creatorIdentity,
                                new ApiClient.Callback<>() {
                                @Override public void onSuccess(ConversationKeyManager.WriteKey key) {
                                    key.close();
                                        runOnUiThread(() -> {
                                            refreshConversationCache();
                                            if (creatorSession.userId().equals(session == null ? null : session.userId())) {
                                                showConversation(conversation);
                                            }
                                        });
                                    }

                                    @Override public void onFailure(ApiClient.ApiFailure failure) {
                                        runOnUiThread(() -> {
                                            if (!creatorSession.userId().equals(session == null ? null : session.userId())) return;
                                            finishGroupCreationWithPendingKey();
                                            handleAuthFailure(failure);
                                        });
                                    }
                                });
                    }

                    @Override public void onFailure(ApiClient.ApiFailure failure) {
                        create.setEnabled(true);
                        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setEnabled(true);
                        dialog.setCancelable(true);
                        dialog.setCanceledOnTouchOutside(true);
                        memberSearch.setEnabled(true);
                        setGroupMemberRowsEnabled(selectedMemberRows, true);
                        showFailureToast(failure);
                        handleAuthFailure(failure);
                    }
                });
            });
            loadFriends.setOnClickListener(view -> {
                if (!networkAvailable) {
                    showToast("Không có kết nối mạng.");
                    return;
                }
                loadFriends.setEnabled(false);
                api.friends(new ApiClient.Callback<>() {
                    @Override public void onSuccess(List<Models.Friend> loadedFriends) {
                        List<Models.Friend> acceptedLoaded = acceptedFriends(loadedFriends);
                        if (acceptedLoaded.isEmpty()) {
                            loadFriends.setEnabled(true);
                            showToast("Cần có bạn bè đã chấp nhận để tạo nhóm.");
                            return;
                        }
                        availableFriends.clear();
                        availableFriends.addAll(acceptedLoaded);
                        java.util.Set<UUID> acceptedIds = new java.util.HashSet<>();
                        for (Models.Friend friend : acceptedLoaded) acceptedIds.add(friend.userId);
                        selectedMembers.retainAll(acceptedIds);
                        loadFriendsState.setVisibility(View.GONE);
                        renderSelectedMembers[0].run();
                        refreshSearchSuggestions[0].run();
                    }

                    @Override public void onFailure(ApiClient.ApiFailure failure) {
                        loadFriends.setEnabled(true);
                        showFailureToast(failure);
                        handleAuthFailure(failure);
                    }
                });
            });
        });
        dialog.show();
    }

    private String groupMemberDisplayName(Models.Friend friend) {
        if (friend == null) return "";
        if (friend.displayName != null && !friend.displayName.isBlank()) return friend.displayName;
        return friend.handle == null ? "" : friend.handle;
    }

    private boolean matchesGroupMemberSearch(Models.Friend friend, String query) {
        if (friend == null || query == null || query.isBlank()) return false;
        String normalizedQuery = query.trim().toLowerCase(Locale.ROOT);
        String displayName = groupMemberDisplayName(friend).toLowerCase(Locale.ROOT);
        String handle = friend.handle == null ? "" : friend.handle.toLowerCase(Locale.ROOT);
        return displayName.contains(normalizedQuery) || handle.contains(normalizedQuery);
    }

    private LinearLayout groupMemberDisplayRow(Models.Friend friend) {
        String displayName = groupMemberDisplayName(friend);
        LinearLayout row = Ui.row(this, 0);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(Ui.dp(this, 8), Ui.dp(this, 4), Ui.dp(this, 8), Ui.dp(this, 4));
        row.setMinimumHeight(Ui.dp(this, 56));
        android.util.TypedValue selectableBackground = new android.util.TypedValue();
        if (getTheme().resolveAttribute(android.R.attr.selectableItemBackground, selectableBackground, true)) {
            row.setBackgroundResource(selectableBackground.resourceId);
        }

        HomeListAvatar avatar = homeListAvatar(displayName);
        bindPeerAvatar(avatar, friend.userId, displayName);
        avatar.setContentDescription("Ảnh đại diện " + displayName);
        LinearLayout.LayoutParams avatarParams = new LinearLayout.LayoutParams(
                Ui.dp(this, 40), Ui.dp(this, 40));
        avatarParams.rightMargin = Ui.dp(this, 12);
        row.addView(avatar, avatarParams);

        TextView name = Ui.titleSmall(this, displayName);
        name.setMaxLines(1);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        row.addView(name, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        return row;
    }

    private void setGroupMemberRowsEnabled(ViewGroup rows, boolean enabled) {
        for (int index = 0; index < rows.getChildCount(); index++) {
            View child = rows.getChildAt(index);
            child.setEnabled(enabled);
            if (child instanceof ViewGroup nested) setGroupMemberRowsEnabled(nested, enabled);
        }
    }

    private void finishGroupCreationWithPendingKey() {
        groupCreationRequestInFlight = false;
        refreshConversationCache();
        if ("group-creation".equals(currentScreenIdentity)) {
            groupCreationReturnTab = null;
            chatFilter = ChatFilter.GROUP;
            showHome(Tab.CHATS);
        }
        showToast("Nhóm đã tạo, nhưng khóa chưa sẵn sàng. Mở nhóm để thử lại.");
    }

    private void showGroupManagement(Models.Conversation conversation) {
        if (conversation == null || !"GROUP".equals(conversation.type)) return;
        CharSequence members = "Thành viên nhóm (" + conversation.memberUserIds.size() + ")";
        boolean active = isActiveGroupMember(conversation);
        CharSequence[] options = active
                ? new CharSequence[] {members, "Thêm thành viên", canDeleteGroup(conversation) ? "Xoá nhóm" : "Rời nhóm"}
                : new CharSequence[] {members};
        new AlertDialog.Builder(this)
                .setItems(options, (dialog, which) -> {
                    Models.Conversation current = selectedConversation;
                    if (current == null || !current.id.equals(conversation.id)) return;
                    if (which == 0) showGroupMembersScreen(current);
                    else if (which == 1) chooseAdditionalGroupMembers(current);
                    else if (canDeleteGroup(current)) confirmCloseGroup(current);
                    else if (canLeaveGroup(current)) confirmLeaveGroup(current);
                })
                .show();
    }

    private void leaveGroupMembersScreen() {
        if (!"group-members".equals(currentScreenIdentity)) return;
        Models.Conversation conversation = groupMembersReturnConversation;
        groupMembersReturnConversation = null;
        if (conversation != null) showConversation(conversation);
        else showHome(Tab.CHATS, ScreenDirection.BACK);
    }

    private void showGroupMembersScreen(Models.Conversation conversation) {
        if (conversation == null || session == null) return;
        removeHomeDataObservers();
        removeGlobalSearchCacheObservers();
        removeConversationMessagesObserver();
        groupMembersReturnConversation = conversation;
        ScreenSwap swap = beginScreenSwap("group-members", ScreenDirection.FORWARD);
        selectedConversation = null;
        profileDestination = null;
        globalSearchField = null;

        LinearLayout page = Ui.column(this, 0);
        page.setBackgroundColor(getColor(R.color.surface));
        LinearLayout toolbar = Ui.row(this, 8);
        toolbar.setBackgroundResource(R.drawable.bg_chat_toolbar);
        toolbar.setPadding(Ui.dp(this, 8), Ui.dp(this, 8), Ui.dp(this, 16), Ui.dp(this, 8));
        ImageButton back = new ImageButton(this);
        back.setImageResource(R.drawable.ic_arrow_back);
        back.setColorFilter(Color.WHITE);
        back.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        back.setBackgroundColor(Color.TRANSPARENT);
        back.setContentDescription("Quay lại cuộc trò chuyện");
        back.setOnClickListener(view -> leaveGroupMembersScreen());
        toolbar.addView(back, new LinearLayout.LayoutParams(Ui.dp(this, 48), Ui.dp(this, 48)));
        TextView title = Ui.titleSmall(this, "Thành viên nhóm (" + conversation.memberUserIds.size() + ")");
        title.setTextColor(Color.WHITE);
        title.setGravity(Gravity.CENTER_VERTICAL);
        title.setMaxLines(1);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        toolbar.addView(title, new LinearLayout.LayoutParams(0, Ui.dp(this, 48), 1));
        page.addView(toolbar, Ui.matchWidthWrap());

        ScrollView scroll = new ScrollView(this);
        hideScrollbars(scroll);
        LinearLayout rows = Ui.column(this, 0);
        int memberHorizontalInset = Ui.dp(this, 16);
        for (UUID memberId : conversation.memberUserIds) {
            String memberName = conversation.memberDisplayNames.get(memberId);
            if (memberName == null || memberName.isBlank()) memberName = "Thành viên";
            final String displayName = memberName;
            LinearLayout row = Ui.row(this, 0);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setMinimumHeight(Ui.dp(this, 72));
            row.setPadding(memberHorizontalInset, Ui.dp(this, 8), memberHorizontalInset, Ui.dp(this, 8));
            HomeListAvatar avatar = homeListAvatar(displayName);
            if (memberId.equals(session.userId()) && ownAvatarBitmap != null && !ownAvatarBitmap.isRecycled()) {
                avatar.showBitmap(ownAvatarBitmap);
            } else {
                bindPeerAvatar(avatar, memberId, displayName);
            }
            LinearLayout.LayoutParams avatarParams = new LinearLayout.LayoutParams(Ui.dp(this, 56), Ui.dp(this, 56));
            avatarParams.rightMargin = Ui.dp(this, 16);
            row.addView(avatar, avatarParams);
            TextView name = Ui.body(this, displayName);
            name.setTextSize(16);
            name.setMaxLines(1);
            name.setEllipsize(android.text.TextUtils.TruncateAt.END);
            row.addView(name, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            row.setContentDescription("Xem thông tin " + displayName);
            row.setOnClickListener(view -> showPersonProfileDialog(memberId, displayName, null, conversation.id));
            rows.addView(row, Ui.matchWidthWrap());
            View divider = new View(this);
            divider.setBackgroundColor(getColor(R.color.outline));
            LinearLayout.LayoutParams dividerParams = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 1));
            dividerParams.setMargins(memberHorizontalInset, 0, memberHorizontalInset, 0);
            rows.addView(divider, dividerParams);
        }
        scroll.addView(rows, new ScrollView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        page.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        root.addView(page, Ui.match());
        finishScreenSwap(swap);
    }

    private boolean isClosedGroup(Models.Conversation conversation) {
        return conversation != null && "GROUP".equals(conversation.type) && "CLOSED".equals(conversation.status);
    }

    private void showClosedGroupHistory() {
        closeConversationEmojiPicker();
        if (conversationComposer != null) {
            if (!conversationSearchActive) hideSoftKeyboard(conversationComposer);
            conversationComposer.setVisibility(View.GONE);
        }
        renderConversationTimeline();
    }

    private boolean isActiveGroupMember(Models.Conversation conversation) {
        return conversation != null && "GROUP".equals(conversation.type)
                && "ACTIVE".equals(conversation.status) && session != null
                && conversation.memberUserIds.contains(session.userId());
    }

    private boolean canDeleteGroup(Models.Conversation conversation) {
        return conversation != null && "GROUP".equals(conversation.type)
                && "ACTIVE".equals(conversation.status) && session != null
                && session.userId().equals(conversation.ownerUserId);
    }

    private boolean canAddGroupMembers(Models.Conversation conversation) {
        return isActiveGroupMember(conversation) && conversation.keyReady;
    }

    private boolean canLeaveGroup(Models.Conversation conversation) {
        return isActiveGroupMember(conversation) && !session.userId().equals(conversation.ownerUserId);
    }

    private void confirmLeaveGroup(Models.Conversation conversation) {
        if (!canLeaveGroup(conversation)) return;
        if (groupLeaveRequestInFlight) {
            showToast("Yêu cầu rời nhóm chưa hoàn tất.");
            return;
        }
        new AlertDialog.Builder(this)
                .setMessage("Xác nhận rời nhóm?")
                .setNegativeButton("Huỷ", null)
                .setPositiveButton("OK", (dialog, which) -> {
                    String accountId = currentAccountId();
                    if (groupLeaveRequestInFlight || accountId == null) return;
                    groupLeaveRequestInFlight = true;
                    api.leaveGroup(conversation.id, accountId, new ApiClient.Callback<>() {
                        @Override public void onSuccess(Void ignored) {
                            groupLeaveRequestInFlight = false;
                            if (!accountId.equals(currentAccountId())) return;
                            refreshConversationCache();
                            if (selectedConversation != null && selectedConversation.id.equals(conversation.id)) {
                                showHome(Tab.CHATS, ScreenDirection.BACK);
                            }
                            showToast("Đã rời nhóm.");
                        }

                        @Override public void onFailure(ApiClient.ApiFailure failure) {
                            groupLeaveRequestInFlight = false;
                            if (!accountId.equals(currentAccountId())) return;
                            showFailureToast(failure);
                            handleAuthFailure(failure);
                        }
                    });
                })
                .show();
    }

    private void confirmCloseGroup(Models.Conversation conversation) {
        if (!canDeleteGroup(conversation)) return;
        new AlertDialog.Builder(this)
                .setMessage("Bạn có chắc muốn xoá nhóm?")
                .setNegativeButton("Huỷ", null)
                .setPositiveButton("Xác nhận", (dialog, which) -> {
                    String accountId = currentAccountId();
                    if (accountId == null) return;
                    api.closeGroup(conversation.id, new ApiClient.Callback<>() {
                        @Override
                        public void onSuccess(Void ignored) {
                            if (!accountId.equals(currentAccountId())) return;
                            if (selectedConversation != null && selectedConversation.id.equals(conversation.id)) {
                                Models.Conversation current = selectedConversation;
                                selectedConversation = new Models.Conversation(current.id, current.type, current.title,
                                        current.ownerUserId, current.keyId, "CLOSED", current.keyReady,
                                        current.keySetupRequired, current.memberUserIds, current.memberDisplayNames,
                                        current.latestSequence, current.latestMessage, current.groupAvatarId);
                                showClosedGroupHistory();
                            }
                            showToast("Đã xoá nhóm.");
                            refreshConversationCache();
                        }

                        @Override
                        public void onFailure(ApiClient.ApiFailure failure) {
                            if (!accountId.equals(currentAccountId())) return;
                            showFailureToast(failure);
                            handleAuthFailure(failure);
                        }
                    });
                })
                .show();
    }

    private void friendActionThenRefresh(UUID userId, String action) {
        if (!requireNetworkForAction()) return;
        api.friendAction(userId, action, new ApiClient.Callback<>() {
            @Override
            public void onSuccess(Void ignored) {
                removeIncomingFriendFromUi(userId);
                refreshFriendshipCache();
                if ("accept".equals(action)) {
                    refreshConversationCache();
                    showToast("Đã đồng ý lời mời kết bạn.");
                } else {
                    showToast("Đã xoá lời mời kết bạn.");
                }
            }

            @Override
            public void onFailure(ApiClient.ApiFailure failure) {
                showFailureToast(failure);
                handleAuthFailure(failure);
            }
        });
    }

    private void removeIncomingFriendFromUi(UUID userId) {
        if (cachedHomeIncomingFriends == null || homeIncomingFriendList == null) return;
        ArrayList<Models.Friend> remainingRequests = new ArrayList<>();
        for (Models.Friend friend : cachedHomeIncomingFriends) {
            if (!friend.userId.equals(userId)) remainingRequests.add(friend);
        }
        cachedHomeIncomingFriends = List.copyOf(remainingRequests);
        renderHomeFriendList(homeIncomingFriendList, cachedHomeIncomingFriends, true);
    }


    private void confirmLogout() {
        new AlertDialog.Builder(this)
                .setTitle("Đăng xuất?")
                .setMessage("Đăng xuất khỏi điện thoại này. Tin nhắn chưa gửi vẫn được giữ lại trên thiết bị.")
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
        clearLocalSession(false);
    }

    private void clearLocalSession(boolean clearSwitchedOutDeviceData) {
        IncomingCallNotification.clear(this);
        directCalls.stop();
        String accountId = currentAccountId();
        UUID deviceId = identity == null ? null : identity.deviceId();
        clearPasswordChangeChallenge(false);
        passwordChangeStartInFlight = false;
        passwordChangeSubmitInFlight = false;
        clearSourceDeviceSwitchQr();
        discardDeviceSwitchQrBitmap();
        homeConversationRows.clear();
        clearAttachmentPreviews();
        if (accountId != null) videoAttachmentCache.clearAccount(UUID.fromString(accountId));
        removeProfileDestinationObserver();
        removeHomeDataObservers();
        removeGlobalSearchCacheObservers();
        removeConversationMessagesObserver();
        if (accountId != null && !profileAvatarCache.clear(accountId)) {
            showToast("Không thể xoá ảnh đại diện đã lưu khỏi thiết bị.");
        }
        if (accountId != null) clearPeerAvatarViewer(accountId);
        if (clearSwitchedOutDeviceData) {
            conversationKeyStore.clearAll();
            conversationKeys.clearPublicContexts();
            if (accountId != null) {
                try {
                    accountIdentities.clear(UUID.fromString(accountId));
                } catch (Exception exception) {
                    showToast("Không thể xoá toàn bộ khóa đã lưu trên thiết bị cũ.");
                }
                chatRepository.cancelOutboxRecovery(accountId);
                chatRepository.clearOutbox(accountId, new ChatRepository.Callback<>() {
                    @Override public void onSuccess(Void ignored) { }
                    @Override public void onFailure(Exception failure) {
                        showToast("Không thể xoá tin nhắn chưa gửi khỏi thiết bị cũ.");
                    }
                });
            }
            try {
                identities.forgetDevice(deviceId);
            } catch (GeneralSecurityException exception) {
                showToast("Không thể xoá danh tính bảo mật của thiết bị cũ.");
            }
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
        realtimeConnectionGeneration++;
        cancelRealtimeReconnect();
        realtimeConnected = false;
        api.clearSession();
        api.clearDeviceSwitchToken();
        deviceSwitchToken = null;
        deviceSwitchAccountId = null;
        deviceSwitchManifest = null;
        deviceSwitchStatus = null;
        deviceSwitchAccountKeyConfirmed = false;
        deviceSwitchStatusInFlight = false;
        deviceSwitchWorkStarted = false;
        mainHandler.removeCallbacks(deviceSwitchPoll);
        pendingMessageReactions.clear();
        session = null;
        profile = null;
        selectedConversation = null;
        cancelConversationHistorySearch();
        conversationHistoryContextMode = false;
        if (conversationSearchField != null) conversationSearchField.setText("");
        conversationSearchGeneration++;
        conversationSearchActive = false;
        conversationSearchQuery = "";
        conversationMessages.clear();
        conversationSearchMessages.clear();
        chatSenderUsersByDevice.clear();
        conversationSearchField = null;
        conversationTitle = null;
        conversationSearchButton = null;
        chatStatus = null;
        conversationSearchResults = null;
        conversationSearchAdapter = null;
        conversationTimelineView = null;
        conversationTimelineAdapter = null;
        conversationComposer = null;
        conversationAttachButton = null;
        conversationImageButton = null;
        conversationSendButton = null;
        realtimeConnectionGeneration++;
        cancelRealtimeReconnect();
        realtimeConnected = false;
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
            return;
        }
        networkAvailable = available;
        if (!available) {
            realtimeConnected = false;
            realtimeConnectionGeneration++;
            cancelRealtimeReconnect();
            if (selectedConversation != null) {
                if (!isClosedGroup(selectedConversation)) {
                    if (conversationSendButton != null) conversationSendButton.setEnabled(true);
                    if (conversationAttachButton != null) conversationAttachButton.setEnabled(true);
                    if (conversationImageButton != null) conversationImageButton.setEnabled(true);
                }
                if (conversationHistoryContextMode) {
                    setConversationContextStatus();
                } else {
                    setChatStatus("");
                }
            }
            return;
        }
        retryUnavailableAttachmentPreviews();
        refreshBoundPeerAvatarViews(null, true);
        conversationOlderAttemptedBefore = 0;
        if (selectedConversation != null && !isClosedGroup(selectedConversation)
                && conversationSendButton != null && conversationAttachButton != null
                && conversationImageButton != null) {
            boolean draft = isPendingDirectConversation(selectedConversation.id);
            conversationSendButton.setEnabled(draft && !pendingDirectCreationInProgress);
            conversationAttachButton.setEnabled(draft);
            conversationImageButton.setEnabled(draft);
            if (!draft) prepareConversationActions(selectedConversation, conversationSendButton,
                    conversationAttachButton, conversationImageButton);
        }
        if (session != null && activityResumed) {
            Session connectedSession = session;
            ensureAccountEcdhKeyRegistered(connectedSession, failure -> {
                if (failure != null) {
                    Log.w(AUTH_DIAGNOSTIC_TAG, "ACCOUNT_ECDH_KEY_NETWORK_REGISTRATION_FAILED"
                            + " failureType=" + failure.getClass().getName());
                }
            });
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
        if (!networkAvailable || (attachmentPreviewOfflineFailures.isEmpty()
                && attachmentPreviewServerFailures.isEmpty())) return;
        attachmentPreviewFailures.removeAll(attachmentPreviewOfflineFailures);
        attachmentPreviewFailures.removeAll(attachmentPreviewServerFailures);
        attachmentPreviewOfflineFailures.clear();
        attachmentPreviewServerFailures.clear();
        if (conversationTimelineAdapter != null && selectedConversation != null) {
            conversationTimelineAdapter.notifyDataSetChanged();
        }
    }

    private void clearAttachmentPreviews() {
        attachmentPreviews.evictAll();
        legacyVideoDownloads.clear();
        attachmentPreviewDownloads.clear();
        attachmentPreviewFailures.clear();
        attachmentPreviewOfflineFailures.clear();
        attachmentPreviewServerFailures.clear();
        videoThumbnailInFlight = null;
    }

    private void connectRealtime() {
        if (session == null || !networkAvailable || api == null) {
            realtimeConnected = false;
            return;
        }
        Session activeSession = session;
        Session latestSession = api.currentSessionOrNull();
        if (latestSession != null && activeSession.userId().equals(latestSession.userId())) {
            activeSession = latestSession;
            session = latestSession;
        }
        final Session connectionSession = activeSession;
        cancelRealtimeReconnect();
        long connectionGeneration = ++realtimeConnectionGeneration;
        realtime.connect(connectionSession, new RealtimeSocket.Listener() {
            @Override
            public void onConnected() {
                if (!isCurrentRealtimeConnection(connectionGeneration, connectionSession)) return;
                cancelRealtimeReconnect();
                mainHandler.postDelayed(realtimeConnectionStableTask, 30_000L);
                realtimeConnected = true;
                directCalls.foreground(session, identity, true);
                setChatStatus("● realtime đang hoạt động");
                syncCurrentAccount();
                refreshConversationReactions();
                // Reconcile friendship state in case an invitation event was missed while disconnected.
                refreshFriendshipCache();
            }

            @Override
            public void onEvent(RealtimeSocket.Event event) {
                if (!isCurrentRealtimeConnection(connectionGeneration, connectionSession)) return;
                chatRepository.handleRealtimeEvent(connectionSession.userId().toString(), event);
                if (event != null && "message.recalled".equals(event.type)
                        && event.conversationId != null && event.messageId != null) {
                    try {
                        removeRecalledVideo(connectionSession, UUID.fromString(event.conversationId),
                                UUID.fromString(event.messageId));
                    } catch (IllegalArgumentException ignored) {
                        // Room still reconciles the recall from the API.
                    }
                }
                if (event != null && "call.changed".equals(event.type)) directCalls.changed(event.callId);
                if (event != null && "conversation.members.changed".equals(event.type)) {
                    syncRecentConversationMessages(connectionSession.userId().toString());
                }
                if (event != null && "message.reaction.changed".equals(event.type)
                        && selectedConversation != null && selectedConversation.id.toString().equals(event.conversationId)
                        && event.messageId != null) {
                    try {
                        UUID messageId = UUID.fromString(event.messageId);
                        if (conversationMessages.stream().anyMatch(message -> messageId.equals(message.wire.id))) {
                            requestMessageReactions(List.of(messageId), true);
                        }
                    } catch (IllegalArgumentException ignored) {
                        // Only server-issued message IDs are accepted.
                    }
                }
                if (event != null && "friendship.changed".equals(event.type)) {
                    if (refreshOpenSearchProfile != null) refreshOpenSearchProfile.run();
                    if (globalSearchField != null && globalSearchField.isAttachedToWindow()
                            && homeSearchResults != null && globalUserSearchQuery.trim().length() >= 2) {
                        scheduleUserSearch(globalUserSearchQuery, homeSearchResults, 0);
                    }
                }
                if (event != null && "profile.avatar.changed".equals(event.type)) {
                    handleProfileAvatarChanged(event);
                }
            }

            @Override
            public void onDisconnected(String reason) {
                if (!isCurrentRealtimeConnection(connectionGeneration, connectionSession)) return;
                realtimeConnected = false;
                directCalls.foreground(session, identity, false);
                if (selectedConversation != null) {
                    setChatStatus("○ realtime tạm ngắt; app vẫn đồng bộ qua REST");
                }
                mainHandler.removeCallbacks(realtimeConnectionStableTask);
                scheduleRealtimeReconnect();
            }
        });
    }

    private boolean isCurrentRealtimeConnection(long generation, Session expectedSession) {
        return generation == realtimeConnectionGeneration
                && session != null
                && session.userId().equals(expectedSession.userId());
    }

    private void scheduleRealtimeReconnect() {
        if (realtimeReconnectScheduled || session == null || !networkAvailable || !activityResumed
                || isFinishing() || isDestroyed()) {
            return;
        }
        long delayMs = Math.min(30_000L, 1_000L << Math.min(realtimeReconnectAttempt, 5));
        realtimeReconnectAttempt = Math.min(realtimeReconnectAttempt + 1, 6);
        realtimeReconnectScheduled = true;
        mainHandler.postDelayed(realtimeReconnectTask, delayMs);
    }

    private void cancelRealtimeReconnect() {
        mainHandler.removeCallbacks(realtimeReconnectTask);
        mainHandler.removeCallbacks(realtimeConnectionStableTask);
        realtimeReconnectScheduled = false;
    }

    private void handleProfileAvatarChanged(RealtimeSocket.Event event) {
        String viewerAccountId = currentAccountId();
        if (viewerAccountId == null || event.userId == null) return;
        UUID changedUserId;
        try {
            changedUserId = UUID.fromString(event.userId);
        } catch (IllegalArgumentException ignored) {
            return;
        }
        if (viewerAccountId.equals(changedUserId.toString())) {
            profileAvatarCache.clear(viewerAccountId);
            clearOwnAvatarMemory(viewerAccountId);
            refreshProfileCache();
            return;
        }

        peerAvatarCache.clear(viewerAccountId, changedUserId.toString());
        String cacheKey = peerAvatarKey(viewerAccountId, changedUserId);
        peerAvatarBitmaps.remove(cacheKey);
        peerAvatarEtags.remove(cacheKey);
        peerAvatarLastRefresh.remove(cacheKey);
        refreshBoundPeerAvatarViews(changedUserId, event.hasAvatar);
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
            ForwardBatch forwarding = visibleForwardBatch;
            boolean showForwarding = forwarding != null && isChatSessionCurrent(forwarding.sendingSession)
                    && selectedConversation != null && forwarding.source.id.equals(selectedConversation.id);
            boolean showStatus = showForwarding || (status != null && (status.startsWith("Đang xem đoạn lịch sử")
                    || (networkAvailable && (status.startsWith("Chưa ") || status.startsWith("Cần ")))));
            chatStatus.setText(showForwarding ? forwarding.progressLabel : showStatus ? status : "");
            chatStatus.setVisibility(showStatus ? View.VISIBLE : View.GONE);
        }
    }

    private boolean requireNetworkForAction() {
        refreshActiveNetworkState();
        if (networkAvailable) return true;
        showToast("Không có kết nối mạng");
        return false;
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
        if (failure != null && "CHAT_FINGERPRINT_CHANGED".equals(failure.code())) {
            if (!isFinishing()) new AlertDialog.Builder(this)
                    .setTitle("Khóa bảo mật đã thay đổi")
                    .setMessage("Hãy xác minh khóa với người bạn đang trò chuyện trước khi tiếp tục.")
                    .setPositiveButton("Đóng", null)
                    .show();
            return;
        }

        if (failure == null) {
            showToast(fallback);
            return;
        }
        int status = failure.httpStatus();
        String message;
        if (failure.requiresSignIn()) {
            message = "Phiên đã hết hạn. Hãy đăng nhập lại.";
        } else if ("GROUP_NONCE_LIMIT_REACHED".equals(failure.code())) {
            message = "Nhóm đã hết hạn mức gửi.";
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
        if ("DEVICE_SWITCHED".equals(failure.code())) {
            showToast("Tài khoản đã được chuyển sang thiết bị mới.");
            clearLocalSession(true);
        } else if ("ACCOUNT_DATA_RESET".equals(failure.code())) {
            clearLocalSession(true);
            showToast("Dữ liệu tài khoản đã được đặt lại. Hãy đăng nhập lại.");
        } else if ("DEVICE_SWITCH_REQUEST_EXPIRED".equals(failure.code()) && deviceSwitchToken != null) {
            clearDeviceSwitchAttempt(true);
            showAuth(AuthScreen.LOGIN, ScreenDirection.BACK);
            showToast("Yêu cầu chuyển đổi đã hết hạn. Hãy đăng nhập lại.");
        } else if (failure.requiresSignIn()) {
            clearLocalSession();
        }
    }

    private void setLoading(Button button, boolean loading, String label) {
        button.setEnabled(!loading);
        if (!loading) button.setText(label);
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

    private enum AuthScreen {
        LOGIN, LOGIN_TOTP, REGISTER, VERIFY_EMAIL, REGISTRATION_SETUP, RESET, RESET_OTP, RESET_PASSWORD, CHANGE_PASSWORD_NEW,
        DEVICE_SWITCH_WAITING, DEVICE_SWITCH_PROGRESS, DEVICE_SWITCH_COMPLETE
    }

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
        ACCOUNT_SECURITY,
        CHANGE_PASSWORD,
        TOTP_SETUP_INTRO,
        TOTP_SETUP_QR,
        TOTP_SETUP_OTP,
        TOTP_DISABLE,
        DEVICES,
        DEVICE_SESSIONS,
        DEVICE_SYNC,
        DEVICE_SYNC_OTP,
        DEVICE_SYNC_PREPARING,
        DEVICE_SYNC_PROGRESS,
        DEVICE_SYNC_CONFIRMATION,
        DEVICE_SYNC_QR
    }

    private enum ChatFilter { DIRECT, GROUP }

    private static final class ReplyJump {
        final MessageContext.ReplyTarget target;
        final Map<View, Drawable> originalForegrounds = new WeakHashMap<>();
        boolean scrollOnRender;

        ReplyJump(MessageContext.ReplyTarget target) {
            this.target = target;
        }
    }

    private static final class DecryptedMessage {
        private final Models.WireMessage wire;
        private final String plaintext;
        private final boolean pending;
        private final String outboxState;
        private final boolean decryptionFailed;
        private final MessageContext context;
        private final AttachmentUploadEntity attachmentUpload;

        private DecryptedMessage(Models.WireMessage wire, String plaintext) {
            this(wire, plaintext, false, null, false);
        }

        private DecryptedMessage(Models.WireMessage wire, String plaintext, boolean pending,
                String outboxState, boolean decryptionFailed) {
            this(wire, plaintext, pending, outboxState, decryptionFailed, null);
        }

        private DecryptedMessage(Models.WireMessage wire, String plaintext, boolean pending,
                String outboxState, boolean decryptionFailed, MessageContext context) {
            this(wire, plaintext, pending, outboxState, decryptionFailed, context, null);
        }

        private DecryptedMessage(AttachmentUploadEntity upload) {
            this(new Models.WireMessage(UUID.fromString(upload.clientMessageId), UUID.fromString(upload.clientMessageId),
                    UUID.fromString(upload.senderDeviceId), UUID.fromString(upload.accountId), 0, null,
                    "ATTACHMENT", "", "", upload.createdAt, List.of(), null, null), "", true, null, false, null, upload);
        }

        private DecryptedMessage(Models.WireMessage wire, String plaintext, boolean pending,
                String outboxState, boolean decryptionFailed, MessageContext context, AttachmentUploadEntity attachmentUpload) {
            this.wire = wire;
            this.plaintext = plaintext;
            this.pending = pending;
            this.outboxState = outboxState;
            this.decryptionFailed = decryptionFailed;
            this.context = context;
            this.attachmentUpload = attachmentUpload;
        }
    }

    private static final class AttachmentUploadUi {
        int percent;
        boolean video;
        AttachmentPreview preview;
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

        static TimelineRow groupClosed() {
            return new TimelineRow("group:closed", null, false, "Trưởng nhóm đã xoá nhóm");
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
            layout.setElevation(dp(activity, 2));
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
            text.setLineSpacing(dp(activity, 2), 1f);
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

        static Button authSecondaryButton(Activity activity, String label) {
            Button button = baseButton(activity, label);
            button.setTextColor(activity.getColor(R.color.primary));
            button.setBackgroundResource(R.drawable.bg_auth_secondary);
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
