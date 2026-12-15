# Kế hoạch triển khai: lưu cục bộ và đồng bộ offline-first

> Thiết kế ngoại tuyến trước khi thống nhất mã hóa. Hợp đồng gói tin và schema đang sử dụng được mô tả trong [giao thức hiện hành](protocol.md).

**Trạng thái:** v1 offline-first đã được triển khai. Phần v2 ở mục 11 đã được tích hợp vào Android code, gồm cache-first UI, hành vi offline cho thao tác cần mạng và hàng đợi text E2EE. Lượt triển khai này chưa xác minh build Android hoặc luồng offline/online trên emulator/thiết bị; xem trạng thái và giới hạn ở mục 11.10.

## Kết quả triển khai v1

- Android dùng Room để lưu snapshot cuộc trò chuyện, bạn bè/lời mời, hồ sơ của chính tài khoản, ciphertext tin nhắn và cursor đồng bộ theo từng tài khoản.
- Ba tab chính đọc Room trước. Đồng bộ REST chạy khi mở lại app, khi Android báo mạng đã xác thực có Internet trở lại và khi WebSocket báo thay đổi; chuyển tab không tự gọi lại API tải danh sách.
- Cuộc trò chuyện hiển thị tin đã cache trước, lấy phần mới theo cursor, tải trang cũ khi cuộn lên và có thể backfill lịch sử khi người dùng tìm trong chat.
- Ảnh đại diện riêng tư được cache thành file app-private theo tài khoản và `avatarUpdatedAt`; ảnh cũ không được dùng khi server đổi phiên bản. Đăng xuất xóa file cache này cùng dữ liệu Room.
- Backend bổ sung truy vấn trang mới nhất/trang cũ có giới hạn và sự kiện `friendship.changed` tối giản sau khi thao tác bạn bè commit. WebSocket chỉ báo thay đổi; REST vẫn cấp dữ liệu và kiểm tra membership.
- Cache bị xóa khi đăng xuất. Android backup vẫn tắt. Dữ liệu bản tin lưu ở Room tiếp tục là ciphertext/envelope; khóa giải mã vẫn nằm trong kho khóa Android hiện có.
- Phạm vi vẫn là đọc offline. Tệp đính kèm chưa tải không mở được offline; không có hàng đợi gửi tin/lời mời khi offline hoặc backup/khôi phục khóa sang thiết bị mới.
- Android `:app:assembleDebug` và backend `npm run build` đã thành công khi kiểm tra kế hoạch v2; automated offline regression và chạy trên emulator/thiết bị vẫn chưa được xác nhận.

## 1. Mục tiêu sản phẩm

Chuyển trải nghiệm từ **network-first** sang **offline-first**:

- Khi mở tab Đoạn chat, Bạn bè hoặc Hồ sơ, giao diện đọc dữ liệu đã lưu trên điện thoại trước. Chuyển tab không phải chờ API.
- Khi mở một cuộc trò chuyện đã dùng trước đó, các tin nhắn đã đồng bộ hiện ra ngay cả khi không có mạng.
- Khi app có mạng lại, app tải phần thay đổi còn thiếu từ mốc đồng bộ đã lưu. Mất kết nối hoặc nhận lặp sự kiện không làm mất hay nhân đôi dữ liệu.
- Backend tiếp tục lưu trạng thái dùng chung và bản tin đã mã hóa để thiết bị có thể đồng bộ/bắt kịp sau khi offline.
- Giữ nguyên E2EE, xác thực thành viên nhóm, quản lý thiết bị và hợp đồng API đang dùng ngoài những endpoint đồng bộ được mở rộng có chủ đích.

### Quyết định mặc định cho phiên bản đầu

1. **Offline đọc:** nằm trong phạm vi bắt buộc.
2. **Offline gửi tin/ gửi lời mời:** là phạm vi riêng ở giai đoạn sau. Không báo “đã gửi” khi server chưa xác nhận.
3. **Dữ liệu offline khả dụng:** là dữ liệu đã tải về thiết bị này trước đó. Cài app trên thiết bị mới cần đồng bộ lại; giải mã lịch sử trên thiết bị mới còn phụ thuộc quy trình chuyển khóa E2EE.
4. **Lịch sử tin nhắn:** ưu tiên tải trang mới nhất để mở chat nhanh, sau đó tải các trang cũ khi cuộn hoặc đồng bộ nền. Khi có mạng đủ lâu, mục tiêu là lưu toàn bộ lịch sử văn bản được thiết bị hiện tại cho phép đọc.
5. **Tệp đính kèm:** metadata của tin có thể xem offline; nội dung file chỉ mở offline nếu file đó đã được tải và cache trên thiết bị.

## 2. Bối cảnh trước triển khai (đã xác nhận khi lập kế hoạch)

| Khu vực | Hiện trạng | Hệ quả cần xử lý |
| --- | --- | --- |
| Android | Java 17, UI chính được dựng trong `MainActivity`; Gradle module hiện khai báo OkHttp, chưa có Room/DB hội thoại cục bộ. | Tạo lớp lưu trữ và repository riêng; không tiếp tục đặt điều phối đồng bộ trong `MainActivity`. |
| Danh sách chat | `showChatsPanel()` gọi `api.conversations()` mỗi lần tạo panel. | Đọc danh sách từ DB trước; chỉ làm mới theo chu kỳ đồng bộ, không theo lần bấm tab. |
| Bạn bè | `loadFriendLists()` gọi riêng API bạn bè và lời mời đến mỗi lần tạo panel. | Lưu snapshot cục bộ; refresh hai snapshot cùng một lượt đồng bộ. |
| Lịch sử chat | `loadMessages(..., false)` đặt `after = 0`; `lastMessageSequence` chỉ là state trong Activity. | Lưu mốc server vào DB theo conversation; mở chat từ local rồi gọi API `after=lastSyncedSequence`. |
| API tin nhắn | `messagesAfter` hiện nhận `after`, sắp thứ tự theo sequence và trả tối đa 100 tin/lượt. | Dùng cursor phân trang cho delta; cần thêm cách tải trang mới nhất/trang cũ cho cache mới hoặc cuộn lịch sử. |
| Realtime | WebSocket báo `message.created` và `attachment.ready`; event chỉ là tín hiệu để client lấy dữ liệu qua REST. | Dùng WebSocket làm tín hiệu đánh thức bộ đồng bộ, không coi event là bản lưu bền vững. Sau reconnect vẫn phải hỏi server từ cursor. |
| Bạn bè | API hiện cung cấp snapshot bạn bè và lời mời đến; chưa có event WebSocket dành cho thay đổi friendship. | Giai đoạn đầu đồng bộ snapshot một lần mỗi lượt refresh/foreground; có thể thêm event báo thay đổi rồi tải lại snapshot. |
| E2EE | Backend giữ ciphertext/envelope/metadata; private key và khóa hội thoại được bảo vệ trên Android. | DB cục bộ lưu wire packet mã hóa; không thêm plaintext hoặc raw key vào DB/log. |
| Khôi phục thiết bị | Tài liệu kiến trúc hiện nêu thiết bị mới không tự giải mã được lịch sử cũ nếu không có private key/envelope phù hợp. | Không quảng cáo local cache là backup khôi phục được sang máy mới; key-transfer/recovery là dự án riêng. |

Tham chiếu mã chính:

- `android/app/src/main/java/com/chatapp/android/MainActivity.java`: `showChatsPanel`, `showFriendsPanel`, `loadFriendLists`, `loadMessages`, `connectRealtime`.
- `android/app/src/main/java/com/chatapp/android/network/ApiClient.java`: `conversations`, `friends`, `incomingFriendRequests`, `messagesAfter`.
- `backend/src/conversations.ts`: snapshot conversations, `messagesAfter`, persist ciphertext và sequence.
- `backend/src/friendships.ts`: snapshot bạn bè/lời mời và thay đổi trạng thái friendship.
- `backend/src/realtime.ts`: các loại event đang phát.
- `android/app/src/main/java/com/chatapp/android/storage/ConversationKeyStore.java`: khóa hội thoại được bọc bằng Android Keystore, lưu dưới vùng `noBackupFilesDir`.
- `docs/architecture.md`, `docs/threat-model.md`, `docs/protocol.md`: các bất biến E2EE, membership và giới hạn khôi phục thiết bị hiện tại.

## 3. Kiến trúc đích

```text
MainActivity / UI
       │ đọc dữ liệu và gửi thao tác
       ▼
ChatRepository  ← seam duy nhất UI dùng để lấy dữ liệu chat/bạn bè
       ├── LocalStore (Room/SQLite riêng tư của app)
       ├── RemoteSource (adapter trên ApiClient hiện có)
       └── SyncCoordinator (cursor, gộp yêu cầu, retry và trạng thái đồng bộ)
                    ▲                         │
                    │ WebSocket báo thay đổi  │ REST snapshot/delta
                    └─────────────────────────┤
                                              ▼
                                  NestJS + PostgreSQL
                                  (trạng thái dùng chung,
                                   ciphertext/envelope)
```

### Nguồn dữ liệu và quyền hạn

- **Giao diện chỉ đọc dữ liệu từ LocalStore.** Repository cập nhật LocalStore từ API; UI không phải chọn giữa “bản mạng” và “bản cache”.
- **Backend là nơi xác nhận trạng thái dùng chung:** quyền thành viên, membership version, sequence của tin nhắn và trạng thái lời mời/bạn bè.
- **LocalStore là bản đọc nhanh của thiết bị hiện tại.** Backend vẫn giữ bản bền vững để đồng bộ lại sau mất mạng/cài mới.
- WebSocket báo “có thay đổi”; REST trả các bản ghi có thẩm quyền. Khi app mất WebSocket, lần đồng bộ tiếp theo dùng cursor để bù sự kiện đã lỡ.

### Module/interface đề xuất

Tạo `ChatRepository` làm module có interface nhỏ cho UI, ví dụ các thao tác ở mức nghiệp vụ: quan sát danh sách hội thoại, quan sát tin nhắn của một conversation, quan sát trạng thái bạn bè/lời mời, yêu cầu đồng bộ và gửi thao tác người dùng. Room DAO, API callback, phân trang và merge nằm bên trong implementation/adapters.

Giữ tích hợp Java-first để phù hợp module Android hiện tại. Có thể dùng Room trên SQLite; không chuyển toàn bộ app sang Kotlin/Compose chỉ để thêm cache. Chỉ `ChatRepository`/use case giải mã wire message trước khi giao dữ liệu hiển thị; không để Activity quản lý Room, cursor hay retry.

## 4. Mô hình dữ liệu Room đề xuất

Đây là schema khởi đầu để agent tinh chỉnh theo DTO thực tế; mọi bảng dữ liệu người dùng phải được phân vùng bằng `accountId`.

### `conversations`

- `accountId`, `conversationId`, loại chat, tiêu đề/metadata cần render.
- `latestSequence`, `latestActivityAt` để sắp xếp danh sách.
- Không dùng `latestSequence` làm cursor nếu chưa ghi đủ message tương ứng.

### `messages`

- `serverMessageId`, `accountId`, `conversationId`, `clientMessageId`, `senderDeviceId`.
- `sequenceNumber`, `membershipVersion`, `protocolVersion`, `packetKind`, `nonce`, `ciphertext`, `createdAt`.
- Lưu envelope của thiết bị nhận được từ API và quan hệ attachment ID theo cách có cấu trúc.
- Unique index tối thiểu theo `(conversationId, sequenceNumber)` và `(senderDeviceId, clientMessageId)`; dùng upsert để retry/event lặp không sinh bản sao.
- Không lưu plaintext, AES content key hay private key. Dùng luồng `MessageCrypto`/`ConversationKeyManager` hiện tại khi render.

### `friendships`

- `accountId`, `otherUserId`, `displayName`, `handle`, `status`, `requestedBy/incomingRequest`, thời điểm snapshot.
- API server là authority; khi snapshot mới không còn quan hệ/lời mời cũ thì local phải cập nhật/xóa trạng thái cũ đúng cách.

### `profile_cache`

- `accountId`, profile ID, handle, display name, các trường riêng tư đang được hiển thị trong tab Hồ sơ, `hasAvatar`, `avatarUpdatedAt` và thời điểm refresh.
- Chỉ dùng cho hồ sơ của tài khoản đã xác thực; không chia sẻ sang API tìm kiếm người dùng công khai.
- Nếu cache bytes ảnh đại diện, lưu thành file riêng trong vùng app-private theo account/profile và avatar update time; không nhét ảnh không giới hạn vào bảng tin nhắn. Khi ảnh chưa cache, dùng placeholder hiện có.

### `conversation_sync_state`

- `accountId`, `conversationId`, `lastSyncedSequence`, `oldestCachedSequence`, `historyComplete`, `lastSuccessfulSyncAt`.
- `lastSyncedSequence` là mốc delta từ server; `oldestCachedSequence` là mốc dùng khi tải lịch sử cũ. Không trộn hai chiều phân trang.

### Quy tắc transaction

Với mỗi trang delta, trong **một transaction local**: upsert message/envelope/attachment relations, sắp xếp/đánh dấu metadata liên quan, rồi mới tăng `lastSyncedSequence` tới sequence cao nhất đã ghi. Khi transaction thất bại, cursor không được tiến lên.

Nếu thêm queue gửi offline về sau, tạo `outbox` riêng theo `clientMessageId`, với trạng thái như `PENDING`, `SENDING`, `SENT`, `RETRY` hoặc `WAITING_FOR_KEY_REFRESH`. Đừng mô hình hóa message chưa được server cấp sequence như message đã xác nhận.

## 5. Luồng đồng bộ

### Đăng nhập lần đầu hoặc DB trống

1. Tải snapshot conversations, friends và incoming requests bằng các API hiện có.
2. Ghi snapshot vào Room; đồng bộ trang tin nhắn mới nhất cho các chat cần hiển thị.
3. Tải các trang cũ khi người dùng cuộn lên; có thể backfill phần còn lại khi mạng ổn định.
4. Ghi trạng thái cache là chưa đầy đủ cho tới khi phân trang lịch sử kết thúc.

### Mở app / app quay lại foreground / WebSocket reconnect

1. Render cache trước, không xóa danh sách hoặc thay bằng spinner chỉ vì đang refresh.
2. Tạo một lượt sync cho tài khoản hiện tại; gộp các lời gọi trùng nhau.
3. Refresh conversation/friend snapshots một lần cho lượt sync nếu dữ liệu đã cũ.
4. Với mỗi conversation cần bắt kịp, gọi `messagesAfter(conversationId, lastSyncedSequence)`; phân trang đến khi hết dữ liệu.
5. Persist từng trang và cursor theo transaction; phát lại state từ Room cho UI.

### Nhận WebSocket event

- `message.created`: kiểm tra event có conversation ID; gọi delta từ cursor Room, kể cả khi conversation không mở nếu muốn cập nhật preview/unread state.
- `attachment.ready`: cập nhật metadata/trạng thái tệp và tải dữ liệu qua API được bảo vệ khi cần.
- `friendship.changed` (nếu bổ sung): chỉ báo hai bên liên quan cần refresh; gọi snapshot friendship authoritative. Không nhét dữ liệu nhạy cảm vào event.
- Mọi event có thể bị mất hoặc lặp. Idempotent upsert và cursor REST mới quyết định trạng thái cuối.

### Phân trang và quyền xem tin nhắn

- Giữ endpoint `after` hiện có cho đồng bộ mới.
- Bổ sung trang mới nhất/trang trước, ví dụ `before=<sequence>&limit=<n>`, để chat dài không phải đọc từ sequence 0 mới tới tin gần đây.
- Thực hiện kiểm tra active membership và `membershipVersion >= joinedMembershipVersion` **trước `LIMIT`** trong SQL. Hiện lọc quyền sau truy vấn có `LIMIT 100` có thể tạo trang rỗng giả cho thành viên mới nếu các dòng đầu tiên đều là tin trước khi họ tham gia.
- Cursor chỉ chạy trong phạm vi account/device/conversation được xác thực; client không thể yêu cầu server trả packet vượt quyền thành viên.

### Bạn bè và lời mời

- Giai đoạn đầu, giữ API snapshot hiện tại; gọi snapshot một lần khi app sync/foreground hoặc khi nhận invalidation event, không gọi theo lần bấm tab.
- Bổ sung event friendship sau transaction commit nếu cần cập nhật tức thời khi cả hai tài khoản online. Reconnect vẫn phải lấy lại snapshot vì WebSocket không lưu hàng đợi bền vững.
- Chỉ thêm delta cursor/event log riêng khi số lượng dữ liệu hoặc tải snapshot chứng minh cần thiết; nếu thêm, phải biểu diễn cả trạng thái rời danh sách (cancel/reject/block), không chỉ record mới.

### Hồ sơ cá nhân

- `v1/me` tiếp tục là nguồn có thẩm quyền cho hồ sơ riêng tư; cache snapshot về Room để tab Hồ sơ hiển thị khi offline.
- Refresh một lần trong lượt sync/foreground hoặc sau khi người dùng sửa hồ sơ, không gọi lại chỉ do tạo lại tab.
- Avatar dùng `hasAvatar`/`avatarUpdatedAt` để xác định cache file có cũ hay không. Ảnh đã upload chưa đồng bộ thì giữ theo luồng upload hiện tại; thay đổi hành vi offline edit avatar nằm ngoài giai đoạn đầu.

## 6. Chính sách offline và E2EE

### Offline đọc

- Offline xem được các bản tin đã lưu trên thiết bị và khóa hội thoại cần thiết còn dùng được.
- Nội dung mới chưa về thiết bị thì chỉ xuất hiện sau lần sync tiếp theo.
- Nếu mất khóa cục bộ, hiển thị trạng thái không mở khóa được; không tự gửi private key lên server hoặc ghi khóa plaintext vào Room.
- Nếu membership nhóm bị thay đổi trong lúc app offline, client chưa thể biết ngay. Khi sync lại phải lấy membership authority từ server và không tải/giải mã packet vượt membership version hiện tại. Dữ liệu đã từng giải mã/lưu trên thiết bị không thể bị thu hồi từ xa hoàn toàn.

### Offline gửi — giai đoạn riêng, chưa bật mặc định

- Chỉ gửi sau khi có thiết kế state rõ: local item là `PENDING`, chưa phải `SENT`; server ACK mới xác nhận.
- Message queue phải có ID ổn định để retry. `clientMessageId` hiện đã được backend dùng để chống gửi trùng theo sender device; retry phải giữ nguyên ID đó.
- Friend action hiện không có cùng giao kèo idempotency với message; trước khi queue offline cần thêm idempotency key hoặc đọc lại state server để hòa giải retry.
- Group message đã mã hóa theo `membershipVersion`/key epoch. Nếu epoch hoặc recipient-device set đã cũ, giữ item chờ đồng bộ khóa/xác nhận người dùng; không gửi mù và không thay khóa tùy tiện.
- Offline attachment upload để giai đoạn sau: cần queue chunk, hash, manifest, retry và cleanup an toàn.

### Lưu trữ và backup

- Chỉ lưu trong vùng app-private; tách mọi row theo account và xóa cache/queue khi logout hoặc đổi tài khoản theo chính sách đã thống nhất.
- Giữ nội dung message ở dạng ciphertext. Metadata như tên bạn bè vẫn là dữ liệu riêng tư, nên không ghi log và phải có chính sách Android Auto Backup rõ ràng.
- Local cache là bản có thể tái tạo từ server, không phải encrypted backup xuyên thiết bị. Không backup Room DB độc lập với Android Keystore key rồi tuyên bố restore được.
- Để khôi phục history sang thiết bị mới cần tiếp tục dùng/quy định lại flow device approval/key sync; tài liệu hiện tại ghi nhận v1 chưa cung cấp private key/envelope lịch sử cho thiết bị mới.

## 7. Kế hoạch chia việc cho agents (đã thực hiện)

Các agent chỉ sửa vùng sở hữu bên dưới. Một agent làm integration/lead chịu trách nhiệm giữ contract chung và ghép thay đổi.

| Workstream | Phạm vi sở hữu | Đầu ra | Phụ thuộc |
| --- | --- | --- | --- |
| A — Android LocalStore | Tạo dependency Room tương thích Java; `data/local` entities, DAO, database/version/migration, repository local adapter. Không sửa `MainActivity`, `ApiClient` hoặc backend. | DB có schema, index, transaction API và truy vấn quan sát snapshot/các cursor; chỉ lưu ciphertext. | Có thể chạy song song với B sau khi thống nhất schema khái niệm ở mục 4. |
| B — Backend sync contract | `backend/src/conversations.ts`, `friendships.ts`, `realtime.ts`; giữ quyền membership và dữ liệu ciphertext. | Filter access trước limit; hỗ trợ latest/before paging additive; event friendship invalidation sau commit nếu cần. Không thêm API plaintext/key. | Có thể chạy song song với A; contract response phải chốt trước C. |
| C — Android Repository/Sync | Tạo `ChatRepository`, `SyncCoordinator`, remote adapter dùng `ApiClient`, coalesce sync, cursor/retry. Tránh UI changes. | API nhỏ cho UI; server response được upsert vào Room; startup/reconnect/event refresh cache; không có direct API fetch từ màn hình đã migrate. | Chờ A DAO và B paging/event contract ổn định. |
| D — Android UI integration | Một agent duy nhất sở hữu `MainActivity.java` trong lượt tích hợp. Thay luồng đọc trực tiếp API thành quan sát repository/local state; giữ UI, navigation và E2EE behavior. | Ba tab và chat mở từ local ngay; trạng thái offline/sync gọn; thao tác người dùng vẫn gọi repository. | Chờ C interface ổn định; không chạy song song với agent khác sửa `MainActivity.java`. |
| Lead/Integrator | Quản lý contract, thứ tự ghép và scope review; không để hai agent cùng sửa `MainActivity`, Gradle dependency block hoặc cùng file DTO. | Một integrated change-set, ghi rõ check nào chạy/chưa chạy và giới hạn restore/key transfer. | Xuyên suốt. |

### Thứ tự phụ thuộc

1. Lead chốt field/schema/API contract và mặc định offline-read-only.
2. A và B có thể triển khai độc lập trong hai thư mục khác nhau.
3. C ghép DAO và API contract, hoàn thiện sync coordinator.
4. D tích hợp `MainActivity` sau khi interface repository ổn định.
5. Lead đọc lại hợp đồng bảo mật, account isolation, group membership và paging trước khi bàn giao.

## 8. Tiêu chí chấp nhận

1. Sau lần tải đầu, chuyển qua lại ba tab chính không phát request tải lại danh sách/hồ sơ chỉ vì đổi tab.
2. Khi có cache, danh sách hội thoại/bạn bè và tin nhắn đã lưu hiển thị trước khi REST refresh hoàn tất.
3. Tắt mạng rồi mở lại app vẫn đọc được lịch sử text đã đồng bộ trên chính thiết bị đó.
4. Bật mạng lại hoặc reconnect WebSocket thì app lấy được đủ thay đổi từ cursor cuối; event lặp không tạo bản ghi lặp; app restart giữa sync không nhảy mất trang.
5. Chat dài tải trang mới nhất trước; cuộn lên tải trang cũ; trạng thái `historyComplete` chỉ đúng sau khi thật sự hết trang.
6. Tin trước thời điểm user tham gia nhóm không lộ ra do lỗi phân trang; tin mới vẫn sync sau các trang bị filter.
7. Friends/incoming requests được refresh sau reconnect và thay đổi online; snapshot mới có thể loại trạng thái đã bị hủy/từ chối/chặn.
8. Hồ sơ riêng của tài khoản hiển thị từ cache khi offline rồi refresh qua `v1/me`; cache không được dùng cho public search.
9. DB không có plaintext message hoặc private key; account switch/logout không render cache account cũ.
10. Không tuyên bố media offline nếu file chưa được tải; không tuyên bố restore E2EE sang thiết bị mới khi key-transfer chưa có.

## 9. Những việc chưa thuộc lượt đầu

- Thay đổi giao thức E2EE, thêm ratchet hoặc đổi cách quản lý key epoch.
- Cho phép offline send, queue friend actions hoặc upload file lớn.
- Backup/restore history có thể giải mã trên thiết bị mới.
- Thay API đăng nhập, search, profile hoặc server thành nơi lưu plaintext.
- Tạo delta/event log DB tổng quát cho mọi domain trước khi snapshot refresh trở thành nút thắt đo được.

## 10. Tài liệu tham khảo

- Android offline-first: <https://developer.android.com/topic/architecture/data-layer/offline-first?hl=en>
- Android Room: <https://developer.android.com/training/data-storage/room?authuser=96>
- Android WorkManager/persistent work: <https://developer.android.com/develop/background-work/background-tasks/persistent?hl=en>
- Android backup security: <https://developer.android.com/privacy-and-security/risks/backup-best-practices?authuser=14>
- Repo contracts: `docs/architecture.md`, `docs/threat-model.md`, `docs/protocol.md`.

## 11. Kế hoạch tiếp nối: offline-first trên toàn app (v2)

**Trạng thái:** phần Android đã được triển khai theo phạm vi mục này; backend contract hiện có được giữ nguyên. Build Android và kiểm tra hành vi trên emulator/thiết bị chưa được xác nhận trong lượt này. Đây là phần mở rộng của v1, không thay thế các quyết định E2EE, Room, account isolation và sync cursor ở các mục trước.

### 11.1 Yêu cầu người dùng và mục tiêu

Người dùng cần sử dụng app khi không có Internet. Các màn hình vẫn mở và vẫn hiển thị dữ liệu đã lưu trên chính điện thoại đó. Chỉ những thao tác thực sự cần server mới bị chặn; UI của thao tác đó vẫn hiện, và khi người dùng bấm lúc offline app phải hiện toast ngắn bằng tiếng Việt:

> Không có kết nối mạng.

Mục tiêu cụ thể:

1. Sau khi tài khoản đã đăng nhập và app từng tải dữ liệu, người dùng mở lại app offline vẫn xem được cache hợp lệ.
2. Điều hướng giữa tab/màn hình không tự phát request chỉ để dựng giao diện.
3. Yêu cầu refresh nền thất bại không xóa snapshot, không thay nội dung bằng màn lỗi server và không hiện toast lỗi như thể người dùng vừa bấm một thao tác.
4. Thao tác online-only không bị ẩn hoặc xóa khỏi UI. Khi người dùng chủ động bấm lúc offline, hiện đúng một toast `Không có kết nối mạng.`, giữ nguyên màn hình và dữ liệu đã nhập.
5. Các thao tác có thể được xếp hàng an toàn, trước tiên là gửi tin nhắn văn bản, thực hiện cục bộ và hiển thị trạng thái chờ server xác nhận.
6. Khi mạng phục hồi, sync nền cập nhật snapshot; hàng đợi gửi lại theo ID ổn định và không tạo bản trùng.
7. Backend vẫn là thẩm quyền cuối cùng cho membership, sequence, session, trạng thái bạn bè và dữ liệu dùng chung. Backend không nhận plaintext hoặc private key.

### 11.2 Quy tắc phân loại thao tác

Mỗi thao tác UI phải thuộc đúng một nhóm sau. Agent không được tự suy luận rằng một API failure là lỗi cache hoặc lặng lẽ bỏ thao tác.

| Loại | Hành vi offline | Ví dụ |
| --- | --- | --- |
| `LOCAL_READ` — đọc tại máy | Đọc LocalStore/cache; không cần kiểm tra mạng trước khi mở màn hình. | Mở chat đã đồng bộ, đọc hồ sơ cache, xem bạn bè/lời mời đã tải, mở tệp đã tải về. |
| `LOCAL_ACTION` — thao tác chỉ tại máy | Thực hiện ngay trên máy; không gửi request. | Điều hướng, xem lịch sử, tìm trong dữ liệu đã cache, đăng xuất khỏi chính điện thoại sau khi xóa phiên/cache theo chính sách hiện có. |
| `QUEUEABLE_WRITE` — có thể xếp hàng | Ghi tác vụ có thể retry vào outbox bền vững, hiện trạng thái `Đang chờ gửi`; chỉ xác nhận `Đã gửi` sau ACK từ server. | Tin nhắn văn bản mã hóa khi app có sẵn khóa/envelope và phiên bản membership cần thiết. |
| `SERVER_REQUIRED` — bắt buộc server | Màn hình vẫn mở. Trước khi gửi request, nếu không có kết nối hợp lệ thì toast `Không có kết nối mạng.`; không báo thành công và không xóa input. | Đăng nhập/đăng ký/OTP, tìm người dùng mới, thu hồi thiết bị khác, đồng bộ thiết bị/khóa, gửi lời mời kết bạn ở phiên bản chưa có outbox, đổi hồ sơ/avatar, thao tác nhóm. |

Không gộp trạng thái “điện thoại có Internet” với “backend đang hoạt động”:

- `OFFLINE`: Android không có mạng đã xác thực Internet. Thao tác `SERVER_REQUIRED` bị chặn bằng toast nêu trên.
- `ONLINE`: có mạng đã xác thực; request vẫn có thể thất bại sau đó.
- `SERVER_UNAVAILABLE` hoặc lỗi HTTP: có kết nối nhưng backend không trả lời/đã từ chối. Hiển thị toast lỗi thao tác theo helper chung, không gọi nhầm là offline.
- Lỗi refresh tự động: không toast; giữ cache và cập nhật trạng thái sync/offline nếu UI cần giải thích dữ liệu đang cũ.

`ConnectivityManager` chỉ là dự đoán trước thao tác. Mọi request đang chạy vẫn phải xử lý trường hợp mạng rớt giữa chừng. Không chỉ dựa vào biểu tượng Wi-Fi hoặc `NET_CAPABILITY_INTERNET`; ưu tiên mạng có `NET_CAPABILITY_VALIDATED`, rồi vẫn bắt lỗi I/O tại request.

### 11.3 Ma trận hành vi theo tính năng

| Tính năng | Được làm offline | Thao tác cần mạng và phản hồi |
| --- | --- | --- |
| Khởi động app với phiên đã lưu | Vào app ở chế độ chỉ đọc, dựng tab từ LocalStore. Có thể hiện trạng thái nhỏ `Ngoại tuyến · dữ liệu đã lưu`; không che nội dung bằng spinner toàn trang. | Tự refresh bị bỏ qua hoặc fail âm thầm; không hiện toast nền. |
| Đoạn chat | Hiện conversation snapshot và tin đã lưu. Tìm trong tin local; cuộn lịch sử cache. | Gửi text được đưa vào outbox theo mục 11.5. Tạo nhóm/quản lý thành viên vẫn cần server. |
| Bạn bè/lời mời | Hiện snapshot gần nhất; thao tác chuyển tab chỉ đọc cache. Tìm bạn bè đã cache. | Tìm tài khoản mới, gửi/chấp nhận/từ chối lời mời hoặc chặn vẫn cần server cho tới khi có idempotent outbox riêng. Bấm lúc offline thì toast và giữ trạng thái cũ. |
| Hồ sơ | Luôn mở và hiển thị `ProfileSnapshot` cùng avatar đúng phiên bản đã cache. | Lưu chỉnh sửa hồ sơ, đổi/upload avatar cần server trong v2. Giữ nguyên giá trị đang nhập và toast khi offline. |
| Thiết bị/phiên đăng nhập | Cho xem danh sách thiết bị/phiên gần nhất đã cache nếu dữ liệu đó được phép lưu. | Đồng bộ khóa/thiết bị, phê duyệt thiết bị mới, thu hồi hoặc đăng xuất thiết bị khác cần server. Màn hình vẫn hiện; bấm offline thì toast. |
| Đăng xuất | Đăng xuất khỏi chính điện thoại này phải chạy được offline và xóa local session/cache theo chính sách hiện hành. | Thu hồi phiên trên thiết bị khác cần mạng. UI phải phân biệt rõ với đăng xuất cục bộ. |
| Xác thực/OTP/mật khẩu | Giữ nguyên màn hình và nội dung người dùng đang nhập. | Đăng nhập mới, đăng ký, gửi/nhập OTP, quên/đổi mật khẩu cần server; khi bấm offline toast, không reset form. |
| Tệp/ảnh | Xem attachment/avatar đã tải về và còn hợp lệ trong cache. | Tải attachment chưa có, upload file/avatar mới hoặc lấy manifest mới cần server; khi thao tác offline toast. Không tuyên bố file chưa cache xem được offline. |
| Đồng bộ | Cache tiếp tục là dữ liệu hiển thị; tự sync khi app quay lại foreground/mạng phục hồi. | Nút “Đồng bộ ngay” là thao tác người dùng; bấm khi offline hiện toast đúng một lần. |

“Toàn app dùng được offline” nghĩa là có thể mở các khu vực, đọc cache và thao tác tại máy; không có nghĩa là dữ liệu chưa bao giờ tải xuống sẽ tự có mặt khi mất mạng, hoặc một thay đổi server sẽ được biết ngay khi điện thoại offline.

### 11.4 Ưu tiên xử lý lỗi Hồ sơ đang thấy

Người dùng báo tab Hồ sơ vẫn hiện `Không kết nối được máy chủ` khi offline. Xử lý đây là lỗi hợp đồng giữa nguồn dữ liệu và UI, không phải yêu cầu đổi câu toast.

Agent Android phải trace end-to-end tối thiểu các điểm sau trước khi sửa:

1. Luồng dựng tab Hồ sơ và mọi entry point đến hồ sơ cá nhân trong `MainActivity`.
2. `ChatRepository.observeProfile`, `syncProfile`, DAO/snapshot của hồ sơ và nơi persist response của `v1/me`.
3. Các callback lỗi gọi `showFailureToast`/`showToast` trong lúc app khởi động, resume hoặc đồng bộ nền.
4. Luồng logout/account switch để xác nhận account cũ không thể phát lại vào Hồ sơ mới.

Hành vi bắt buộc sau sửa:

- Đọc profile từ Room/cache trước khi bắt đầu refresh `v1/me`.
- Thất bại refresh nền khi offline không gọi toast, không ghi đè snapshot bằng `null`/rỗng và không điều hướng khỏi Hồ sơ.
- Nếu có snapshot: tiếp tục hiển thị snapshot và avatar cache; ghi nhận sync cũ/offline riêng nếu cần.
- Nếu chưa có snapshot nhưng phiên local còn account identity: mở Hồ sơ với các trường local đã biết và placeholder cho dữ liệu chưa tải; không dựng giả giá trị server.
- Nếu người dùng chủ động bấm refresh/lưu một chức năng `SERVER_REQUIRED`: toast `Không có kết nối mạng.` nếu đang offline.
- Nếu có Internet nhưng endpoint lỗi: dùng thông báo lỗi server hiện có qua shared toast; không báo `Không có kết nối mạng.`.
- Không thay layout/profile UX ngoài phần cần để giữ cache và biểu diễn trạng thái offline/sync.

### 11.5 Hàng đợi gửi tin nhắn văn bản offline

Đây là bước mở rộng để thao tác chat có ích khi offline, thay vì chỉ cho đọc. Bản đầu của outbox chỉ gồm text message; attachment upload, friend actions và chỉnh sửa profile offline chưa nằm trong outbox này.

#### Bản ghi và trạng thái

Outbox Room phải phân vùng theo `accountId`, có ít nhất:

- `accountId`, `conversationId`, `clientMessageId` UUID ổn định, thời điểm tạo.
- Packet mã hóa đã chuẩn bị: ciphertext, nonce, protocol metadata, membership/key version và các envelope cần gửi.
- Trạng thái `PENDING`, `SENDING`, `SENT`, `FAILED` hoặc `WAITING_FOR_KEY_REFRESH`.
- Số lần thử/thời điểm retry và mã lỗi nội bộ đã chuẩn hóa; không lưu raw exception/token.

Không lưu message plaintext, AES content key hoặc private key trong outbox. Dùng luồng E2EE hiện tại và Android Keystore. Không tự đổi key epoch hoặc recipient set khi retry.

#### Luồng gửi

1. Người dùng bấm gửi offline. Nếu packet có thể được tạo an toàn bằng key/envelope và membership data đang có trên thiết bị, persist outbox trước rồi hiển thị message local ở trạng thái `Đang chờ gửi`.
2. Nếu không thể tạo packet an toàn vì thiếu key/device bundle hoặc trạng thái hội thoại cần server, giữ nội dung trong composer/draft và không tạo message giả `SENT`. Nếu đang offline, hiện toast `Không có kết nối mạng.`; nếu đang online thì lấy trạng thái/key cần thiết qua luồng phù hợp hoặc báo lỗi bảo mật cụ thể, không gắn nhãn nhầm là mất mạng.
3. Worker/coordinator gửi khi mạng phục hồi. Dùng lại đúng `clientMessageId` trên mọi retry để backend chống trùng theo sender device.
4. Khi nhận server ACK, atomically gắn `serverMessageId`/`sequenceNumber`, cập nhật message sang `SENT`, cập nhật cursor và dọn trạng thái retry.
5. Với lỗi mạng tạm thời, giữ `PENDING` và retry có giới hạn/backoff; không toast lặp cho từng retry nền.
6. Với lỗi vĩnh viễn, hiện trạng thái thất bại trên đúng message và toast ngắn theo UI feedback rule. Cho phép retry thủ công khi điều kiện đã được đáp ứng.
7. Với group membership/key epoch đã thay đổi, chuyển sang `WAITING_FOR_KEY_REFRESH`; tải trạng thái authoritative khi có mạng rồi mới gửi hoặc yêu cầu người dùng xử lý. Không gửi packet có membership version cũ một cách mù quáng.

Trong lượt triển khai Android này, backoff bắt đầu ở 30 giây và tăng theo lũy thừa đến tối đa 30 phút; sau 8 lần tự gửi không thành công, tin nhắn chuyển sang `FAILED` để người dùng chủ động chạm gửi lại. Retry thủ công đặt lại bộ đếm. Đây là chính sách client; server vẫn quyết định ACK, sequence và quyền thành viên.

Worker phải sống qua process death/restart. Trước khi thêm dependency, kiểm tra dependency/job scheduling hiện có; nếu cần WorkManager, đề xuất một dependency cụ thể, có phiên bản tương thích và không nâng cấp dependency khác ngoài yêu cầu này.

#### Logout/account isolation

- Outbox và cache luôn lọc theo tài khoản hiện tại; không bao giờ gửi item của account A bằng token account B.
- Khi account bị logout, không chạy worker của account đó.
- Trước khi xóa một outbox còn `PENDING`, UI phải có chính sách minh bạch (giữ và tạm dừng theo account hoặc hỏi xác nhận xóa); không âm thầm làm mất tin chưa gửi.
- Android backup vẫn tắt; không restore outbox/ciphertext độc lập với identity và key của device.

### 11.6 Trạng thái UI và phản hồi lỗi

- Mọi kết quả tức thời của một thao tác người dùng (thành công, thất bại, validation) đi qua shared Vietnamese toast helper của Android UI surface.
- Toast offline phải ngắn và chính xác: `Không có kết nối mạng.` Không hiện raw exception, URL, status code hoặc thông tin token.
- Không toast cho auto-sync/background refresh/retry; đó không phải thao tác vừa được người dùng gọi.
- Cache đang cũ/offline là trạng thái có thể kéo dài; nếu cần giải thích, hiện indicator nhỏ không chặn tương tác và không biến thành form error.
- Không hiện `Đã gửi`/`Đã đồng bộ` trước ACK. Với outbox, trạng thái chờ/đang gửi/thất bại nằm trên item cụ thể.
- Với action online-only, check connectivity khi người dùng bấm chứ không ẩn hoặc vô hiệu hóa toàn màn hình khi offline. Chặn request trước khi gửi nếu offline, rồi vẫn xử lý lỗi mạng rớt sau check.

### 11.7 Phân công cho agents và quyền sở hữu file

Lead/integrator chốt interface trước khi chạy song song. Không có hai agent cùng sở hữu/sửa một file trong cùng thời điểm. `MainActivity.java` chỉ có một owner trong suốt tích hợp.

| Workstream | Sở hữu file/khu vực | Đầu ra | Phụ thuộc |
| --- | --- | --- | --- |
| A — Connectivity policy | File mới trong `android/app/src/main/java/com/chatapp/android/data/` cho trạng thái mạng và chính sách preflight; không sửa `MainActivity.java`, `ApiClient.java`, Room hay backend. | API nội bộ gọn để hỏi trạng thái Internet đã xác thực và trả kết quả `ONLINE/OFFLINE`; không phụ thuộc UI. | Có thể chạy song song với B/C sau khi lead chốt tên/interface. |
| B — Cache-first reads/Profile | `ChatRepository.java`, `data/local/` ngoại trừ `ChatLocalDatabase.java` khi D đang tích hợp, `ProfileAvatarCache.java`; không sửa `MainActivity.java`, `ApiClient.java` hoặc backend. | Sửa snapshot/Profile fallback, chứng minh auto refresh không xóa cache/không báo lỗi thao tác; kiểm tra account isolation. | Có thể song song A/C; interface observable giữ ổn định cho D. |
| C — Backend/outbox contract | `backend/src/conversations.ts` và backend test/spec tương ứng; chỉ sửa friendship/session files nếu lead chấp thuận thêm queue cho action đó. | Audit `clientMessageId`, membership check, ACK/error contract và khả năng retry; thêm regression checks nếu backend contract thiếu. Backend chỉ lưu ciphertext/envelope/metadata. | Song song A/B; interface ACK cần chốt trước D. |
| D — Android message outbox | File mới cho Room outbox/worker/use case; sở hữu đăng ký entity vào `ChatLocalDatabase.java`; không sửa `MainActivity.java`, `ApiClient.java`, `ChatRepository.java` hoặc backend. | Outbox bền vững, idempotent retry, account isolation, states và public package-private interface cho caller. | Chờ C audit contract và B xác nhận Room transaction/schema ownership. |
| E — Android UI integration | Owner duy nhất của `MainActivity.java` và adapter request liên quan trong `ApiClient.java`; không thay schema Room/backend khi chưa qua owner tương ứng. | Tích hợp observer cache-first cho mọi màn hình, sửa Profile toast, nối Network policy cho `SERVER_REQUIRED` actions, nối outbox gửi text; giữ layout/navigation. | Sau khi A/B/C/D công bố interface. |
| Lead/reviewer | Chốt contract, thứ tự ghép, bảo mật, acceptance matrix và review cuối; không stage/commit/push. | Một thay đổi tích hợp; báo rõ command/evidence, device runtime evidence và giới hạn còn lại. | Xuyên suốt. |

Thứ tự thực hiện:

1. Lead lập inventory mọi màn hình và API call; đánh nhãn từng thao tác bằng `LOCAL_READ`, `LOCAL_ACTION`, `QUEUEABLE_WRITE` hoặc `SERVER_REQUIRED`.
2. Lead chốt interface connectivity, profile observable và outbox; ghi response/ACK assumptions hiện có trước khi giao việc.
3. A, B, C làm song song vì sở hữu vùng khác nhau.
4. D triển khai outbox sau khi backend contract được xác minh; không tự sửa API hay schema backend.
5. E tích hợp UI sau khi A/B/C/D hoàn tất; E là agent duy nhất sửa `MainActivity.java`.
6. Lead kiểm tra acceptance matrix, security invariants, migrations/build/test và không tuyên bố device pass nếu chưa chạy trên emulator/device.

### 11.8 Phạm vi để sau v2

- Offline queue cho lời mời/kết bạn, block, group creation/member mutations cho tới khi có idempotency và trạng thái hòa giải rõ ràng.
- Offline attachment upload/download chưa cache: cần thiết kế chunk retry, hash, manifest và cleanup riêng.
- Sửa/xóa message sau gửi offline; thay đổi E2EE protocol/ratchet/key epoch.
- Backup hoặc khôi phục lịch sử giải mã được sang thiết bị mới.
- Bất kỳ luồng nào upload private key/raw key hoặc lưu plaintext message trong backend/Room.

### 11.9 Tiêu chí nghiệm thu v2

#### Profile và nền tảng offline

1. Đăng nhập online, để profile/avatar cache, bật airplane mode và mở lại Hồ sơ: thông tin đã cache vẫn hiện; không có toast `Không kết nối được máy chủ` từ refresh nền.
2. Tắt mạng trong lúc app đang ở Hồ sơ: tab không biến mất, không reset dữ liệu, không hiện trang lỗi; trạng thái offline có thể nhận biết được.
3. Trên cache trống nhưng còn local account identity, Hồ sơ vẫn mở với dữ liệu đã biết và placeholder, không bịa dữ liệu server.
4. Bật mạng lại: `v1/me` cập nhật Room và avatar đúng version; UI đổi theo observable source mà không cần rời vào lại tab.
5. Đổi account/logout không render snapshot/avatar của tài khoản trước.

#### Hành vi SERVER_REQUIRED

6. Từng action trong inventory vẫn có thể mở UI khi offline.
7. Khi bấm action online-only offline, đúng một toast `Không có kết nối mạng.`, không gửi request, không đóng màn hình, không mất dữ liệu form.
8. Mạng rớt sau preflight cũng được xử lý an toàn; không báo thành công sớm.
9. Có Internet nhưng backend lỗi được phân biệt với offline; auto refresh vẫn không tạo toast liên tiếp.
10. “Đăng xuất khỏi máy này” offline vẫn xóa phiên/cache cục bộ; thu hồi thiết bị khác offline không giả báo thành công.

#### Message outbox

11. Tin nhắn hợp lệ gửi lúc offline hiện `PENDING`/`Đang chờ gửi`, vẫn tồn tại sau process death và app restart.
12. Khi reconnect, tin được gửi với cùng `clientMessageId`, được xác nhận đúng một lần và có sequence do server cấp.
13. Mất mạng trong retry không tạo nhiều bản và không phát toast nền liên tục.
14. Thiếu key/envelope hoặc membership epoch cũ không bị gửi mù; item/draft được giữ và trạng thái giải thích được.
15. Account A không thể gửi outbox của account B.

#### E2EE và lưu trữ

16. Room/outbox/log không có plaintext message hoặc private key/raw conversation key.
17. Backend vẫn chỉ persist packet mã hóa/envelope/metadata theo contract hiện có.
18. Server vẫn kiểm tra active membership và membership version; cache offline không được xem là quyền server authoritative.
19. File chưa cache không được tuyên bố sẵn sàng offline; dữ liệu cache không được quảng bá là backup/restore liên thiết bị.

### 11.10 Kiểm chứng bắt buộc khi triển khai

- Automated: unit/regression tests cho trạng thái mạng, no-toast background refresh, profile cache fallback, form preservation, idempotent outbox retry, membership/key-staleness và account isolation. Nếu hiện chưa có test seam/framework, agent phải ghi rõ thiếu gì và tạo test tối thiểu phù hợp mà không dựng mock infrastructure lớn.
- Build: backend build/typecheck và Android `:app:assembleDebug`; thêm backend/Room tests cần thiết theo thay đổi.
- Device: first sync online → airplane mode → force-stop/reopen → xem chat/bạn bè/hồ sơ → bấm một action online-only → bật mạng → sync → xác nhận item pending gửi đúng một lần.
- Report riêng: compile/test evidence, emulator/device evidence, server/database state nếu kiểm tra, và hành vi chưa được xác nhận. Không suy diễn runtime success từ build pass.

#### Kết quả lượt tích hợp

- Android code cho cache-first UI, thao tác server-only khi offline và encrypted text outbox đã được cập nhật; backend không đổi vì contract `clientMessageId` và membership version hiện có được tái sử dụng.
- XML manifest đã được parse thành công. Automated test chưa chạy.
- `:app:assembleDebug` chưa hoàn tất: tải Gradle bị môi trường chặn socket; lần dùng Gradle cache cục bộ sau đó bị từ chối quyền truy cập vào cache/output của project. Đây là giới hạn môi trường, không phải kết quả build thành công.
- Chưa chạy trên emulator/thiết bị; do đó chưa xác nhận airplane mode, process death, reconnect, ACK hoặc trạng thái server/database. Các mục acceptance 1–19 vẫn cần kiểm chứng runtime.
