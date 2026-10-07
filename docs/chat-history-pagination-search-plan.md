# Kế hoạch: tải lịch sử chat theo trang và tìm kiếm toàn bộ lịch sử

**Trạng thái:** Kế hoạch triển khai, chưa thay đổi mã nguồn trong tài liệu này.  
**Liên quan:** Bổ sung cho [offline-first-sync-plan.md](offline-first-sync-plan.md), không thay thế các quyết định về cache offline, E2EE, tài khoản và đồng bộ đã ghi ở đó.

## 1. Mục tiêu người dùng

Sửa luồng tải tin nhắn để giao diện chỉ tải phần dữ liệu đang cần:

1. Màn hình chính chỉ cần tên cuộc trò chuyện, thời gian hoạt động và **một tin nhắn mới nhất làm preview** cho mỗi cuộc trò chuyện. Mở lại màn hình chính không được tải toàn bộ lịch sử của từng chat.
2. Khi mở một chat, hiển thị **20 tin mới nhất** từ cache trước. Nếu có mạng, cập nhật trang 20 tin mới nhất từ server ở nền.
3. Khi cuộn lên gần đầu lịch sử đang hiển thị, lấy **trang 20 tin cũ hơn**. Tiếp tục như vậy đến khi hết lịch sử mà tài khoản hiện tại được phép xem.
4. Tìm kiếm trong chat phải xét **toàn bộ lịch sử có thể truy cập**, không chỉ các tin đang hiện trong timeline. Kết quả xuất hiện dần trong lúc quét; việc tìm kiếm không làm timeline chứa toàn bộ tin.
5. Khi offline, vẫn hiện trang tin và tìm được trong phần lịch sử đã cache. Nếu cache chưa đủ, giao diện phải nói rõ kết quả ngoại tuyến chỉ bao phủ phần đã lưu.

## 2. Hiện trạng và nguyên nhân đã xác nhận

| Khu vực | Mã hiện tại | Tác động |
| --- | --- | --- |
| Đồng bộ tài khoản | `data/SyncCoordinator.java`: `syncAccount()` gọi `syncAllCachedConversations()`, hàm này lần lượt gọi `syncConversationOnMain()` cho mọi conversation đã cache. | Mỗi lần đồng bộ tài khoản có thể phát sinh yêu cầu tin nhắn cho hàng loạt chat, dù màn hình chính chỉ cần preview. |
| Trang đầu lịch sử | `SyncCoordinator.MESSAGE_PAGE_SIZE` đang là `100`; chat chưa có cursor gọi `latestMessages(..., 100)`. | Mở một chat mới/cache trống lấy nhiều hơn mức UI cần. |
| Observer timeline | `data/ChatRepository.java`: `observeMessages()` biến toàn bộ `MessageDao.observeConversation()` thành danh sách wire message. DAO truy vấn mọi row của chat. | Chat nhiều lịch sử làm Room phát và chuyển đổi danh sách lớn mỗi khi có thay đổi. |
| Render timeline | `MainActivity.observeConversationMessages()` giải mã danh sách observer phát ra; `renderConversationTimeline()` xóa rồi dựng lại toàn bộ message view. | Mỗi emission có thể gây tải CPU, nhấp nháy/trạng thái tải lặp và chậm khi quay lại chat. |
| Mở chat | `MainActivity.loadMessages()` gọi `chatRepository.syncConversation()`; sync hiện tại có thể đọc nhiều trang delta liên tiếp. | Cập nhật tin mới và dựng trang lịch sử đang xem bị ghép vào cùng một luồng. |
| Tìm kiếm | `MainActivity.openConversationSearch()` gọi ngay `loadAllOlderMessages()`; `ChatRepository.loadAllOlderMessagesPage()` lặp tải trang đến `historyComplete`. | Mở tìm kiếm, kể cả trước khi nhập từ khóa, đã kéo toàn bộ phần lịch sử còn thiếu về máy. |
| Tìm kết quả | `openConversationSearchHit()` chép toàn bộ `conversationSearchMessages` vào timeline để cuộn tới kết quả. | Một kết quả tìm kiếm có thể lại làm timeline dựng toàn bộ lịch sử. |
| API và bảo mật | `ApiClient` đã có `latestMessages`, `messagesBefore`, `messagesAfter`; backend áp dụng membership rồi trả ciphertext/envelope. Không có API tìm plaintext. | Có thể phân trang bằng API hiện tại. Vì E2EE, việc so khớp nội dung phải diễn ra trên thiết bị sau giải mã. |
| Dữ liệu preview | `GET /v1/conversations` trả `latestMessage`; `ChatLocalStore.replaceConversationSnapshot()` lưu metadata và encrypted latest message vào Room. | Màn hình chính có thể cập nhật preview mà không tải trang lịch sử của mọi chat. |

Các vị trí mã nên bắt đầu khi triển khai:

- `android/app/src/main/java/com/chatapp/android/data/SyncCoordinator.java`
- `android/app/src/main/java/com/chatapp/android/data/ChatRepository.java`
- `android/app/src/main/java/com/chatapp/android/data/local/MessageDao.java`
- `android/app/src/main/java/com/chatapp/android/data/local/ChatLocalStore.java`
- `android/app/src/main/java/com/chatapp/android/data/local/ConversationSyncStateEntity.java`
- `android/app/src/main/java/com/chatapp/android/MainActivity.java`
- `android/app/src/main/java/com/chatapp/android/network/ApiClient.java`
- Chỉ xem/sửa `backend/src/conversations.ts` nếu phát hiện API hiện tại không đáp ứng giới hạn và cursor cần thiết.

## 3. Nguyên tắc thiết kế

### 3.1 Tách ba luồng dữ liệu

- **Preview màn hình chính:** một wire message gần nhất cho mỗi chat, nhận cùng conversation snapshot. Không gọi endpoint lịch sử cho toàn bộ danh sách.
- **Timeline chat:** một cửa sổ giới hạn tin đang xem; mở chat đọc local trước, sau đó nạp trang mới nhất từ server và các trang cũ khi người dùng cuộn.
- **Tìm kiếm:** một tác vụ riêng, có thể quét mọi trang để đáp ứng yêu cầu tìm toàn bộ lịch sử. Tác vụ này không nạp toàn bộ lịch sử vào timeline.

Không dùng thao tác đồng bộ danh sách chính để thực hiện backfill lịch sử. Không dùng cờ/cursor của timeline để khẳng định toàn bộ lịch sử đã được tải nếu mới chỉ đọc trang mới nhất.

### 3.2 Giữ E2EE

- Room tiếp tục chỉ giữ wire packet mã hóa, envelope và metadata hiện tại; không thêm plaintext tin nhắn hoặc chỉ mục tìm kiếm plaintext bền vững.
- Server vẫn lọc theo active membership/membership version và trả các trang ciphertext như hiện nay.
- Tìm kiếm giải mã trên thiết bị, xử lý nội dung trong worker, chỉ giữ kết quả plaintext cần hiển thị trong bộ nhớ của phiên tìm kiếm. Xóa/cancel phiên khi đóng chat, đổi chat, đổi tài khoản hoặc đổi truy vấn.
- Nếu thiếu khóa hoặc không giải mã được một số tin, không được kết luận “không có kết quả” như thể đã quét đầy đủ. Báo trạng thái rằng một phần lịch sử không thể giải mã/tìm kiếm.

### 3.3 Giữ các cursor độc lập

- `lastSyncedSequence` tiếp tục biểu thị tiến độ đồng bộ xuôi đã được xác nhận; chỉ tăng trong transaction khi các bản ghi của delta tương ứng đã lưu thành công.
- `oldestCachedSequence`/`historyComplete` tiếp tục mô tả biên lịch sử cache theo quy tắc hiện có; không cập nhật chúng chỉ vì timeline đang hiển thị 20 tin.
- Cursor cuộn lịch sử là sequence nhỏ nhất đang hiển thị; nó không phải cursor đồng bộ xuôi.
- Trang latest không được làm cho app tin rằng các tin ở giữa cursor cũ và trang latest đã được đồng bộ đầy đủ. Nếu sau khi mở chat cần catch-up delta, xử lý riêng và không chặn việc hiện 20 tin ban đầu.

## 4. Hành vi đích theo luồng

### 4.1 Vào/refresh màn hình chính

1. Đọc snapshot chat từ Room và render ngay.
2. Khi đến hạn refresh hoặc có tín hiệu realtime/reconnect, tải conversation snapshot; snapshot đã gồm metadata và `latestMessage` của từng chat.
3. Lưu snapshot/preview bằng transaction hiện có. UI quan sát Room nên preview từng hàng được cập nhật tại chỗ.
4. Bỏ việc tự động duyệt toàn bộ `conversationIds` rồi gọi `messagesAfter` cho từng chat trong `syncAccount()`/các đường refresh snapshot.
5. Thay đổi mới của một chat có thể kích hoạt đồng bộ có mục tiêu tới đúng chat đó. Reconnect vẫn phải refresh snapshot để cập nhật preview và trạng thái; không dùng reconnect làm lý do tải lịch sử tất cả chat.
6. Preview của chat không có tin mới là trạng thái rỗng bình thường; không gọi `latestMessages` cho từng chat chỉ để tìm lại thứ snapshot đã cung cấp.

### 4.2 Mở một chat

1. Đăng ký nguồn local có giới hạn, lấy 20 tin mới nhất sắp xếp tăng dần theo sequence để dựng timeline theo chiều đọc.
2. Hiện cache ngay; không xóa nội dung để thay bằng placeholder khi bắt đầu network request.
3. Khi có mạng, yêu cầu `GET /v1/conversations/:id/messages?latest=true&limit=20`, upsert wire message vào Room trong transaction và cập nhật preview/cursor phù hợp.
4. Nếu offline, giữ nguyên cache; nếu cache rỗng thì hiện trạng thái chưa có lịch sử đã lưu, không treo màn hình chờ server.
5. Mở chat không gọi `loadAllOlderMessages()`, không đọc mọi row vào một LiveData và không dựng các message view ngoài cửa sổ đã tải.
6. Khi có delta tin mới cho chat đang mở, merge/upsert theo `messageId`/sequence và chỉ cập nhật phần timeline cần thiết. Không tải bù lịch sử cũ để hiển thị một tin mới.

### 4.3 Cuộn lên tải lịch sử cũ

1. Khi scroll gần đầu, chặn gọi lặp nếu cùng conversation/cursor đang tải.
2. Tải một trang tối đa 20 tin có sequence nhỏ hơn tin cũ nhất đang hiển thị.
3. Ưu tiên dùng trang local đã cache nếu biết vùng đó liên tục. Khi cache chưa đủ/không chắc đầy đủ và đang online, lấy trang server authoritative bằng `messagesBefore(conversationId, beforeSequence, 20)`; upsert và trả trang đã gộp, không nhân đôi tin.
4. Nếu offline, trả các tin cũ đã cache trước. Khi cache không còn tin cũ hơn, giữ màn hình và thông báo lịch sử cũ hơn chưa được lưu trên thiết bị.
5. Khi server trả dưới 20 tin hoặc trang rỗng theo contract, đánh dấu đã tới đầu lịch sử có thể xem. Không phát request lặp vô hạn tại cùng cursor.
6. Chèn trang vào đầu danh sách và giữ nguyên vị trí/anchor của tin đang xem để màn hình không nhảy xuống hoặc mất vị trí.
7. Giao diện chỉ giữ số trang người dùng đã mở trong timeline hiện tại. Tải trang kế tiếp không dựng lại toàn bộ lịch sử có trong Room; cân nhắc giới hạn/virtualization nếu việc cuộn lâu có thể làm số view phình lớn.

### 4.4 Tìm kiếm toàn bộ lịch sử chat

1. Chỉ bắt đầu truy vấn khi người dùng nhập từ khóa khác rỗng; mở ô tìm kiếm chưa được phép backfill lịch sử.
2. Debounce thao tác nhập, gắn generation/cancellation token theo tài khoản, conversation và query để kết quả cũ không ghi đè kết quả mới.
3. Tìm trong dữ liệu Room đã cache trước để hiện kết quả sớm. `historyComplete` chỉ chứng minh lịch sử cache đầy đủ tới high-water đã đồng bộ; nó không chứng minh đã có tin mới nhất trên server.
4. Nếu online, kiểm tra trang mới nhất. Khi cache đã đầy đủ tới high-water cũ, quét lùi theo `messagesBefore(..., 20)` để nối phần mới kể từ high-water đó với vùng cache liên tục. Nếu cache chưa đầy đủ nhưng cặp `oldestCachedSequence`/`lastSyncedSequence` chứng minh được một vùng liên tục, quét từ latest về đến vùng đó rồi tiếp tục từ biên cũ tới đầu lịch sử. Nếu không chứng minh được coverage liên tục, quét server từ trang mới nhất đến trang cũ nhất. Không bắt đầu từ `oldestCachedSequence` một cách mù quáng.
5. Mỗi trang được lưu dưới dạng ciphertext vào Room, giải mã/so khớp trên worker và phát kết quả tăng dần. Không chờ quét xong toàn bộ mới hiển thị kết quả đầu tiên.
6. Hiển thị tiến độ theo số tin/trang đã quét; API không trả tổng số bản tin nên không giả lập phần trăm. Kết thúc thành công chỉ khi đã đi tới đầu lịch sử server cho phép.
7. Khi offline, tìm tất cả cache cục bộ. Nếu `historyComplete` là false, gắn nhãn kết quả có thể chưa đầy đủ và giải thích cần mạng để quét phần chưa cache.
8. Khi request lỗi giữa chừng, giữ kết quả đã tìm, cho biết phạm vi mới quét được là một phần và cho phép thử lại/tiếp tục. Không đổi nội dung chat hoặc mất query.
9. Kết quả sắp theo tin mới trước và dedupe theo message ID/sequence. Để tránh dựng hàng nghìn view, render danh sách kết quả theo lô (ví dụ 50 kết quả/lô) hoặc virtualize; người dùng vẫn phải truy cập được toàn bộ kết quả, không đặt giới hạn cứng số kết quả được hiển thị.
10. Chọn một kết quả chỉ tải một cửa sổ context có giới hạn quanh sequence đó từ Room, sau đó đóng tìm kiếm, cuộn tới tin và highlight. Không chép toàn bộ tập kết quả/tin đã quét vào `conversationMessages`.
11. Chuẩn hóa tìm kiếm tối thiểu không phân biệt hoa/thường và Unicode. Đề xuất hỗ trợ tìm tiếng Việt không phân biệt dấu (`ban` khớp `bạn`) bằng chuẩn hóa NFD, bỏ combining marks và chuẩn hóa `đ/Đ`; cần dùng cùng hàm cho query và nội dung.

## 5. Interface/Module đề xuất

### 5.1 `ChatRepository` / lịch sử conversation

UI không tự tạo cursor hay gọi `ApiClient` trực tiếp. Bổ sung/điều chỉnh một interface nhỏ ở lớp repository cho các ca dùng:

- Quan sát hoặc đọc trang mới nhất giới hạn 20 tin.
- Yêu cầu trang cũ trước một sequence với kết quả cho biết `hasMore`/`historyComplete`.
- Yêu cầu tải một cửa sổ có giới hạn quanh một sequence cho thao tác mở kết quả tìm kiếm.
- Đồng bộ mới của một conversation cụ thể, nếu luồng realtime cần nó.

Implementation điều phối Room trước, REST khi cần, coalesce yêu cầu cùng account/conversation/cursor, ghi wire rows và trạng thái liên quan nguyên tử. Không để `MainActivity` tự phân trang qua Room/API.

### 5.2 DAO và truy vấn Room

- `MessageDao.observeConversation()` hiện trả mọi row; không dùng nó cho timeline sau thay đổi.
- Dùng truy vấn lấy N sequence lớn nhất rồi trả ASC (hoặc observer bounded tương đương) cho trang latest.
- Thêm truy vấn `getBefore(accountId, conversationId, beforeSequence, limit)` trả DESC nội bộ; adapter đảo thành ASC trước khi render.
- Có thể thêm `getAround(sequence, beforeLimit, afterLimit)` cho context kết quả. Mọi truy vấn chạy qua executor/Room, không cho phép đọc đồng bộ trên UI thread.
- Dùng unique index/upsert hiện có để đảm bảo cùng trang đến từ snapshot, scroll và search không tạo bản sao.
- Trước khi dựa vào `oldestCachedSequence`/`lastSyncedSequence` để bỏ qua trang server, xác minh chúng thật sự xác định một vùng cache liên tục trong mọi luồng hiện tại. Nếu không, thêm metadata coverage cần thiết hoặc quét server để bảo đảm không bỏ sót. Chỉ thêm schema/table/migration khi cần; nếu thêm, phải có migration từ database version 3, giá trị mặc định an toàn cho cache cũ và không xóa lịch sử đang lưu.

### 5.3 `SyncCoordinator`

- Tách hằng trang lịch sử (`HISTORY_PAGE_SIZE = 20`) khỏi kích thước/cách chạy delta xuôi hiện tại; không dùng một hằng cho cả preview, history và delta.
- Tạo luồng tải trang latest cho chat đang mở, độc lập với vòng `messagesAfter`.
- Bỏ sweep toàn bộ conversation để lấy message pages trong `syncAccount()` và các refresh snapshot. Có thể giữ refresh snapshots, profile/friends theo hợp đồng hiện tại.
- Giữ targeted sync/realtime nếu cần, nhưng giới hạn nó vào chat bị tác động. Làm rõ việc delta có thể có nhiều trang; nó không được làm timeline phình thành mọi lịch sử.
- Backward paging nhận cursor do UI/repository truyền vào, lưu trang theo transaction và không sửa forward delta cursor.
- Gộp yêu cầu cùng cursor; guard account generation để logout/đổi tài khoản không ghi nhầm dữ liệu.

### 5.4 Module tìm kiếm lịch sử

Đưa vòng lặp “đọc cache → lấy page server nếu cần → giải mã → normalize → match → phát kết quả/tiến độ → dừng/cancel” vào một module riêng (ví dụ `ConversationHistorySearch`), thay vì để Activity điều khiển tất cả. Module nhận adapter nguồn trang lịch sử và adapter giải mã E2EE; interface caller chỉ cần gửi account/chat/query, hủy phiên và nhận update.

UI chịu trách nhiệm hiển thị progress/results và thao tác chọn kết quả. Module không được biết View hierarchy hay render timeline. Worker search không được ghi log plaintext hoặc lưu query/content vào Room/preferences/analytics.

## 6. Trạng thái cần có trong UI

| Tình huống | Hành vi |
| --- | --- |
| Có cache, đang refresh trang mới | Hiển thị tin cache; refresh chạy nền, không thay danh sách bằng màn hình loading. |
| Chat mới, cache rỗng | Hiện loading ngắn cho trang đầu; lỗi mạng kết thúc thành trạng thái rỗng/offline dễ hiểu. |
| Đang tải trang cũ | Hiện chỉ báo nhỏ ở đầu timeline; giữ anchor và nội dung đang xem. |
| Đã tới đầu lịch sử | Không gửi thêm request; thể hiện đã hết lịch sử theo quyền truy cập hiện tại. |
| Offline, còn tin cache cũ | Cho cuộn các trang cache. Khi chạm biên cache, nói rõ cần mạng để tải cũ hơn. |
| Đang tìm toàn lịch sử online | Kết quả tăng dần và dòng tiến độ `Đang quét lịch sử · đã kiểm tra N tin`. |
| Tìm offline với cache đầy đủ | Cho biết đã tìm hết lịch sử có trên thiết bị. |
| Tìm offline với cache chưa đầy đủ | Hiện kết quả cache, ghi rõ có thể thiếu tin chưa tải. |
| Một số tin không giải mã được | Giữ kết quả tìm thấy và gắn trạng thái phạm vi không đầy đủ; không báo “không có kết quả” tuyệt đối. |
| Đổi query/chat/tài khoản khi đang tìm | Hủy publish của generation cũ; request đang bay có thể được bỏ kết quả (wire page đã tải có thể giữ lại như cache hợp lệ sau khi xác nhận account còn đúng). |

## 7. Các gói công việc cho agent

Thực hiện theo thứ tự; nếu chia agent thì giao mỗi gói theo file ownership để tránh sửa đồng thời `MainActivity.java`/`SyncCoordinator.java`.

### Gói A — Chặn tải lịch sử từ màn hình chính

- Audit mọi call site `syncAccount`, `syncConversations`, `syncConversation` từ `MainActivity`, realtime và reconnect.
- Đổi `syncAccount()` và refresh snapshot để không gọi `syncAllCachedConversations()`.
- Giữ snapshot conversation/latestMessage được lưu trong Room để preview màn hình chính đầy đủ.
- Đảm bảo realtime chỉ đồng bộ conversation bị thay đổi; không chạy sweep khi mở lại app.
- Rà soát `lastSyncedSequence`: không tiến cursor chỉ dựa vào latest preview.
- File chính: `SyncCoordinator.java`, có thể `ChatRepository.java`/realtime adapter nếu call site nằm ở đó.

### Gói B — Truy vấn Room và phân trang timeline

- Thêm DAO query bounded latest và bounded before; không truyền mọi message row lên UI.
- Thêm repository interface cho trang 20 tin; local-first, remote page khi cần/mạng sẵn có.
- Dùng `latestMessages(limit=20)` cho trang mở chat và `messagesBefore(limit=20)` cho cuộn lên.
- Lưu page ciphertext trong transaction, giữ tách biệt cursor xuôi và cursor lịch sử.
- Quy định xử lý cache liên tục/chưa liên tục. Nếu các state hiện tại không chứng minh được một trang cache phủ liên tục, không được đánh dấu đã hết lịch sử; lấy trang authoritative từ server khi online hoặc báo partial khi offline.
- File chính: `MessageDao.java`, `ChatRepository.java`, `SyncCoordinator.java`, `ChatLocalStore.java`, `ConversationSyncStateEntity.java` nếu cần.

### Gói C — Timeline UI giới hạn

- Đọc 20 tin Room mới nhất trước và cập nhật sau khi remote page được lưu.
- Xóa việc timeline observe/decrypt/render toàn bộ history.
- Cuộn lên nạp thêm đúng 20 tin trước boundary hiện tại, chặn request trùng và giữ vị trí scroll.
- Giữ số view trong mức hợp lý; không gọi `removeAllViews()` rồi dựng hàng nghìn tin sau mỗi emission.
- Cập nhật luồng realtime để tin mới nối vào cuối mà không xóa trang cũ đang đọc.
- File chính: `MainActivity.java` và adapter/view timeline nếu được tách.

### Gói D — Tìm kiếm full-history an toàn E2EE

- Thay `loadAllOlderMessages()` gọi khi vừa mở ô tìm kiếm bằng tác vụ tìm kiếm chỉ chạy khi query có nội dung.
- Quét Room trước; khi cache chưa hoàn tất và online, quét từ latest về oldest theo page 20 để bảo đảm không bỏ qua gap cache.
- Giải mã/so khớp ở worker, phát kết quả/progress tăng dần, hỗ trợ cancel/debounce/generation và dedupe.
- Cache các wire page đã lấy; không persist plaintext, index plaintext hoặc raw key.
- Chọn kết quả tải context window giới hạn, không đẩy corpus vào timeline.
- File chính: module mới `ConversationHistorySearch` cùng adapter phù hợp; `MainActivity.java`; `ChatRepository.java`/DAO/API nếu cần.

### Gói E — Tích hợp, hồi quy và báo cáo

- Xác nhận phiên bản cache Room cũ mở được nguyên vẹn. Chỉ tạo migration nếu schema thực sự đổi.
- Đo/quan sát số request và số row/view: home không gọi `messagesAfter` cho mọi chat; mở chat lấy latest 20; mỗi thao tác scroll lấy nhiều nhất một logical page 20; tìm kiếm online đi hết mọi trang nhưng timeline vẫn bounded.
- Kiểm tra E2EE, account isolation, sequence/cursor, cache dedupe và trạng thái khi server lỗi/offline.
- Báo tách biệt kết quả compile/automated và runtime emulator; không coi build pass là chứng minh paging hoạt động trên thiết bị.

## 8. Tiêu chí chấp nhận

### Home và đồng bộ

1. Từ 1 chat hoặc hàng chục/hàng trăm chat, mở lại màn hình chính không tải từng trang lịch sử của mọi chat.
2. Danh sách chat vẫn có preview tin gần nhất từ Room/snapshot và được cập nhật sau snapshot/realtime.
3. Đổi tab hoặc quay về home không làm `messages` observer phát toàn bộ lịch sử lên `MainActivity`.
4. Không mất cập nhật tin mới, không nhân đôi message khi cùng tin đến từ snapshot, REST, realtime hoặc outbox ACK.

### Timeline

5. Mở chat có cache: timeline hiển thị local trước và chỉ dựng trang 20 tin mới nhất ban đầu.
6. Mở chat cache trống có mạng: trang đầu yêu cầu tối đa 20 tin; tin được lưu mã hóa trong Room.
7. Cuộn lên mỗi lần tải tối đa 20 tin cũ hơn, theo thứ tự đúng, không lặp sequence và giữ anchor.
8. Nhiều trang cache có thể mở offline; chạm biên cache khi offline không làm crash, không xóa trang đang xem và báo rõ giới hạn.
9. Tới đầu lịch sử không phát request tiếp tục tại cùng cursor.
10. Tin đến mới trong lúc chat đang mở xuất hiện mà không buộc tải/dựng toàn bộ phần lịch sử cũ.

### Search

11. Mở search nhưng chưa nhập query không phát chuỗi request lịch sử.
12. Query có kết quả ở trang cũ nhất vẫn tìm thấy khi online, dù những trang đó chưa từng được mở trong timeline.
13. Kết quả local xuất hiện trước trong lúc quét online; progress phản ánh số tin/trang thực tế đã kiểm tra.
14. Cache chưa đủ + offline cho kết quả local kèm trạng thái partial; cache đầy đủ + offline tìm đủ cache.
15. Tin không giải mã được không làm app tuyên bố chắc chắn không có kết quả.
16. Đổi query/chat/account không để kết quả task cũ lọt vào UI mới.
17. Chọn kết quả mở đúng tin trong context window nhỏ, không đưa toàn bộ kết quả/lịch sử vào timeline.
18. Không có plaintext message, query, khóa nội dung hoặc index plaintext được ghi vào Room/log/preferences/analytics.

## 9. Kiểm chứng đề xuất cho lượt triển khai

Không chạy trong lúc lập kế hoạch. Agent triển khai cần dùng kiểm chứng rẻ nhất nhưng bao phủ đúng rủi ro:

- Test DAO/repository: lấy latest 20, before 20, rỗng, trùng trang, full/partial cache và cập nhật cursor transaction.
- Test coordinator: `syncAccount` không duyệt cached conversations; targeted sync chỉ chạm conversation liên quan; cùng cursor không sinh request song song.
- Test search: hit ở page đầu/giữa/cuối; match không dấu; query đổi khi request đang chạy; offline cache đủ/chưa đủ; key thiếu; duplicate messages.
- Build Android app sau khi code hoàn tất; không cần sửa backend nếu giới hạn route hiện tại đáp ứng.
- Emulator/runtime: có nhiều chat và lịch sử dài; quan sát Network/DB/UI: home chỉ lấy snapshot/preview, mở chat 20 tin, cuộn từng 20, search hit cũ nhất, bật airplane mode và mở lại phần cache.
- Ghi rõ thiết bị, seed data, request count/page size, kết quả, lỗi và phần chưa kiểm chứng.

## 10. Rủi ro và cách xử lý

| Rủi ro | Cách xử lý |
| --- | --- |
| Đổi `MESSAGE_PAGE_SIZE` toàn cục làm delta sync thay đổi ngoài ý muốn | Tách riêng `HISTORY_PAGE_SIZE=20`; giữ delta size/contract hiện tại cho tới khi được đánh giá riêng. |
| Snapshot latest message có sequence cao hơn local cursor | Chỉ coi là preview; không giả định tin ở giữa đã cache. Giữ cursor xuôi và dùng cursor lịch sử/server page để lấy phần thiếu. |
| Local có các đoạn lịch sử rời rạc | Không suy luận `historyComplete` từ “đang có một số row”. Khi online, dùng trang cursor server authoritative; khi offline, báo kết quả/lịch sử partial nếu không có coverage chứng minh. |
| Search toàn bộ chat rất dài tốn mạng/CPU | Chỉ chạy sau khi có query, debounce, progress/cancel, xử lý tuần tự hoặc concurrency nhỏ, cache ciphertext để lần sau không tải lại. Không giới hạn phạm vi tìm nếu UI báo đã hoàn tất toàn lịch sử. |
| Khóa cũ không khả dụng | Tiếp tục scan phần còn lại, đếm/ghi nhận tin bỏ qua và đánh dấu kết quả chưa đầy đủ; không log plaintext hoặc chi tiết khóa. |
| Nhiều message view sau khi cuộn nhiều trang | Không render corpus tìm kiếm trong timeline; dùng trang/cửa sổ giới hạn và bảo toàn scroll anchor. |
| Cache Room cũ | Ưu tiên không đổi schema. Nếu cần migration thì giữ toàn bộ message rows và gán coverage cũ là chưa xác nhận thay vì giả định đầy đủ. |

## 11. Quyết định cần giữ nhất quán khi triển khai

- **20** là giới hạn cho trang hiển thị/history/search; delta realtime là luồng riêng, không đổi giới hạn ngầm.
- **Home không backfill message history.** Nó chỉ đọc cache/snapshot và preview gần nhất.
- **Mở chat không đồng nghĩa tải hết lịch sử.** Nó mở cửa sổ mới nhất và tải cũ theo yêu cầu cuộn.
- **Search có quyền quét toàn bộ lịch sử** vì người dùng chủ động yêu cầu, nhưng kết quả và tiến độ được stream; nó không biến timeline thành toàn bộ lịch sử.
- **Server không tìm plaintext.** App giải mã trên thiết bị để tìm; E2EE và quyền membership hiện tại được giữ nguyên.
- **Offline search chỉ bảo đảm trên dữ liệu đã lưu.** Nếu còn lịch sử server chưa cache, app nói rõ phạm vi chưa thể tìm khi offline.
