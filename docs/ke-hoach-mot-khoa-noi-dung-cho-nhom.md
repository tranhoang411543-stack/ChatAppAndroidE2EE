# Kế hoạch dùng một khóa nội dung suốt vòng đời nhóm chat

**Trạng thái** — Đã duyệt và triển khai trong mã nguồn. Các phần đối chiếu mô tả giao thức trước khi sửa. Xem [giao thức hiện hành](protocol.md) và [quy trình cắt chuyển](../backend/README.md#chuyển-sang-giao-thức-một-khóa-nhóm).

## 1. Kết quả cần đạt

- **Một nhóm, một khóa AES-128.** Khi nhóm khởi tạo khóa, thiết bị chủ nhóm sinh 16 byte ngẫu nhiên và gán một `keyId`. Khóa và `keyId` giữ nguyên khi gửi tin, thêm người, rời nhóm, đổi thiết bị hoặc đóng nhóm. Mọi tin chữ, gói mô tả tệp và khối ảnh/tệp của nhóm dùng khóa đó với nonce riêng cho từng lần mã hóa.
- **Thêm người chỉ cấp khóa cho thiết bị mới vào nhóm.** Thiết bị của người thêm mở khóa nhóm hiện có, rồi bọc đúng khóa đó cho từng thiết bị đang hoạt động của những người được thêm. Mỗi thiết bị nhận một `key envelope`, tức gói chứa khóa nhóm đã mã hóa cho chính thiết bị đó. Các envelope của thành viên đang ở trong nhóm được dùng tiếp.
- **Rời nhóm là thay đổi quyền truy cập.** Backend cập nhật trạng thái thành viên và thu hồi quyền gọi API nhóm. Các thành viên còn lại tiếp tục gửi bằng cùng khóa. Nếu người đã rời sau đó được thêm lại, thiết bị của họ nhận envelope qua luồng thêm thành viên.
- **Bỏ phiên bản thành viên khỏi cả định dạng dùng chung.** Kế hoạch hiểu yêu cầu là bỏ `membershipVersion` trên đường chạy của cả GROUP và DIRECT vì hai loại hội thoại dùng chung AES-GCM, gói tin và khối tệp. DIRECT tiếp tục dẫn xuất khóa từ ECDH cấp tài khoản và ngữ cảnh hội thoại. `keyId` nhận diện khóa và với GROUP có một giá trị cố định suốt vòng đời nhóm.
- **Cắt chuyển dứt điểm.** Android và backend mới dùng duy nhất định dạng mới. Gỡ API, bộ mã hóa/giải mã, xử lý lỗi, truy vấn, fixture và seed phục vụ riêng định dạng trước. SQL và Room migration đã có trong lịch sử được giữ trong chuỗi nâng cấp để cài đặt và nâng cấp DB. Bản mã trước cắt chuyển được xử lý ở bước dữ liệu, ngoài đường gửi và đọc thông thường.

### Quyền đọc sau khi thay đổi thành viên

Theo đề xuất, thành viên mới tải được lịch sử đang phục vụ của nhóm sau khi được cấp đúng envelope. Toàn bộ lịch sử này dùng cùng khóa. Backend chặn yêu cầu tải bản mã hoặc gửi tin của người đã rời. Nếu họ vẫn giữ khóa và lấy được bản mã qua nguồn khác, họ cũng có thể giải mã tin gửi sau khi rời. Đây là giới hạn của việc dùng cùng một khóa suốt vòng đời nhóm.

## 2. Đối chiếu với mã nguồn hiện tại

| Điểm sửa | Hiện trạng đã đối chiếu | Thay đổi dự kiến |
| --- | --- | --- |
| Khởi tạo khóa | `ConversationKeyManager.ensureCurrent` gọi API trạng thái. Khi `active_key_id` trống, app có thể tạo khóa qua `createKeyEpoch`. V24 có thể lưu nhiều khóa cho một nhóm. | Chỉ thiết lập lần đầu. Ràng buộc PostgreSQL giữ tối đa một hàng khóa cho mỗi nhóm và khóa con trỏ ghi sau khi đã gán. [ConversationKeyManager.java](../android/app/src/main/java/com/chatapp/android/crypto/ConversationKeyManager.java), [conversations.ts](../backend/src/conversations.ts), [V24](../backend/src/main/resources/db/migration/V24__unified_chat_encryption.sql) |
| Thêm người | `GroupMemberAdditionManager` tải các trang khóa lịch sử, mở từng khóa, gửi batch envelope theo `itemId` rồi gọi commit. Backend kiểm tra độ đầy đủ theo mọi khóa lịch sử. | Chuẩn bị thiết bị đích, bọc một khóa cho mỗi thiết bị, gửi envelope trong yêu cầu commit. Gỡ API `history` và API stage `envelopes` của luồng thêm người. [GroupMemberAdditionManager.java](../android/app/src/main/java/com/chatapp/android/crypto/GroupMemberAdditionManager.java), [group-additions.ts](../backend/src/group-additions.ts) |
| Rời hoặc đóng nhóm | `leaveGroup` tăng `membership_version`, ghi `left_membership_version` và đặt `active_key_id=NULL`. App thiết lập khóa ghi ở lần kế tiếp. | `leaveGroup` cập nhật trạng thái và quyền của đúng người rời. Đóng nhóm khóa quyền ghi, giữ khóa để mở lịch sử đối với thành viên có quyền. [conversations.ts](../backend/src/conversations.ts), [MainActivity.java](../android/app/src/main/java/com/chatapp/android/MainActivity.java) |
| Nonce và gửi tin | `reserveChatNonces` giữ chỗ trước khi mã hóa, ràng buộc `(keyId, nonce)` và ngừng dùng khóa ghi khi lượt đặt mới vượt hạn mức. DTO và SQL kiểm tra cả `membershipVersion`. | Giữ sổ nonce theo khóa và xử lý hết hạn mức theo GROUP hoặc DIRECT. Gỡ kiểm tra phiên bản, dùng khóa hội thoại đúng và trạng thái thành viên thực tế trong transaction. [chat-keys.ts](../backend/src/chat-keys.ts) |
| AAD, envelope và tệp | `MessageCrypto` đưa `membershipVersion` vào AAD tin, khối tệp và ngữ cảnh HKDF/AAD bọc khóa. App so trường này giữa gói mô tả và manifest. | Gỡ trường khỏi ba dạng ngữ cảnh và mọi điểm đọc/ghi. Dùng một byte layout đã chốt cho cả hai phía và sửa fixtures theo byte layout mới. [MessageCrypto.java](../android/app/src/main/java/com/chatapp/android/crypto/MessageCrypto.java), [AttachmentDownloader.java](../android/app/src/main/java/com/chatapp/android/storage/AttachmentDownloader.java), [attachments.ts](../backend/src/attachments.ts) |
| Đổi máy QR | `profiles.ts` và `AuthService` đếm các khóa nhóm theo mốc tham gia/rời. Máy đích mở và ACK theo `keyId`. | Lấy tối đa một khóa cho mỗi nhóm mà tài khoản đang là thành viên. Bọc cho đúng máy đích, mở rồi ACK. Kiểm tra phạm vi token chờ chuyển ở các API khóa và xem trước lịch sử. [profiles.ts](../backend/src/profiles.ts), [auth.service.ts](../backend/src/auth.service.ts) |
| Model và Room | `Models`, `ApiClient`, `ConversationEntity`, `MessageEntity` và `MessageOutboxEntity` đều giữ `membershipVersion`. Room hiện ở schema 5. | Chuyển serializer, parser và entity về `keyId`. Tạo migration Room 5→6 cho dữ liệu chat, đồng bộ và outbox. [Models.java](../android/app/src/main/java/com/chatapp/android/model/Models.java), [ApiClient.java](../android/app/src/main/java/com/chatapp/android/network/ApiClient.java), [ChatLocalDatabase.java](../android/app/src/main/java/com/chatapp/android/data/local/ChatLocalDatabase.java) |

## 3. Luồng sử dụng và hợp đồng API

### Tạo nhóm và cấp khóa lần đầu

1. Giữ thao tác tạo hội thoại và danh sách thành viên. API trạng thái khóa trả `keyId` và loại hội thoại. Nếu nhóm chưa được gán khóa, thiết bị chủ nhóm lấy public bundle của toàn bộ thiết bị đang hoạt động, gồm cả thiết bị mình.
2. Android xác minh chữ ký và fingerprint, sinh khóa nội dung, bọc cho toàn bộ thiết bị trên và gửi `POST /v1/conversations/{id}/group-key` với `keyId` và `recipientEnvelopes`. API này thay cho `POST /{id}/key-epochs`.
3. Backend khóa hàng hội thoại, kiểm tra thiết bị chủ nhóm và so khớp chính xác tập người nhận trước khi ghi khóa, envelope và con trỏ trong cùng transaction. Gửi lại đúng yêu cầu trả kết quả đã ghi. Hai yêu cầu tạo đồng thời chỉ có một khóa được gán. App đọc lại trạng thái khi kết quả lần đầu bị mất.
4. `GET /v1/conversations/{id}/keys/{keyId}` trả envelope gắn với thiết bị gọi và bộ khóa công khai của thiết bị đã bọc. Android mở và lưu khóa dưới lớp mã hóa bảo vệ bởi Keystore. Thiết bị thiếu envelope nhận thông báo khóa chưa sẵn sàng. Luồng thêm thành viên hoặc đổi thiết bị thực hiện việc cấp envelope theo quyền tương ứng.

### Thêm thành viên

1. Giữ `POST /v1/conversations/{id}/member-additions` để chuẩn bị. Backend xác thực người thêm, bạn bè được chọn, giới hạn 100 thành viên và thiết bị đang hoạt động của đúng những người được thêm. Phản hồi gồm `operationId`, `keyId` của nhóm và public bundle của các thiết bị đích.
2. `GroupMemberAdditionManager` lấy khóa của nhóm một lần qua `keyForId`. Với mỗi thiết bị đích, app dùng `MessageCrypto.wrapGroupKey` để tạo envelope với salt và nonce bọc mới. Gửi danh sách envelope cùng `keyId` trong `POST /v1/conversations/{id}/member-additions/{operationId}/commit`. Envelope chứa `recipientDeviceId`, `hkdfSalt`, `nonce` và `encryptedContentKey`. Backend lấy ID thiết bị bọc từ phiên xác thực.
3. Commit khóa hàng nhóm và yêu cầu, rồi kiểm tra lại thành viên thực hiện, hạn của yêu cầu, quan hệ bạn bè, sức chứa, `keyId`, danh sách thiết bị và fingerprint. Tập envelope phải khớp đúng thiết bị đích, mỗi thiết bị xuất hiện một lần. Thiết bị đích đổi trong lúc chuẩn bị thì yêu cầu cần được chuẩn bị lại.
4. Ghi thành viên và envelope trong cùng transaction. Gắn kết quả commit với `operationId` để lần gửi lại nhận kết quả đã ghi, tránh thêm trùng hoặc ghi đè envelope của thiết bị đang trong nhóm. Phát sự kiện thay đổi thành viên sau commit. Thành viên mới tải **envelope cho chính thiết bị đó** qua API khóa hiện có.

Ví dụ nhóm A–B đang dùng một khóa được nhận diện bằng `keyId=K`. A thêm C. Nếu C có một thiết bị đang hoạt động, thiết bị A tạo đúng một envelope dành cho thiết bị C. Sau commit, A, B và C cùng dùng khóa gắn với `keyId=K`. Các envelope đang phục vụ A và B được dùng tiếp.

### Rời nhóm, đóng nhóm và đổi thiết bị

- **Rời nhóm.** Trong transaction cùng khóa hàng nhóm với thao tác gửi và thêm người, chuyển thành viên sang `LEFT`. Thu hồi envelope và ACK **được cấp cho thiết bị của người rời**. Giữ public bundle và envelope họ từng bọc cho các thành viên còn ở lại để các thiết bị đó tiếp tục mở được khóa. Làm hết hạn đặt chỗ nonce và đánh dấu upload dở của họ trong nhóm, đồng thời hủy yêu cầu thêm thành viên dở do họ khởi tạo. Sổ nonce vẫn ghi nhận các nonce đã cấp.
- **Quyền đọc và ghi.** Kiểm tra trạng thái thành viên `ACTIVE` khi đọc tin, lấy envelope, mở manifest hoặc tải khối. Khi ghi, kiểm tra thêm thiết bị đang hoạt động, trạng thái nhóm, khóa đúng và nonce hợp lệ. API căn cứ vào phiên xác thực và tư cách thành viên để cấp quyền. Giới hạn phạm vi sự kiện realtime và push theo người được nhận.
- **Đóng nhóm.** Owner đóng nhóm theo quyền đang có. Giữ bản ghi khóa và envelope để đọc lịch sử đã được cấp quyền.
- **Đổi máy QR.** Máy nguồn bọc một khóa cho mỗi nhóm đủ điều kiện, dành riêng cho thiết bị đích. Máy đích mở và ghi khóa vào kho cục bộ, sau đó ACK theo `keyId`. Backend so khớp các nhóm cần chuyển và ACK trước khi kích hoạt máy mới. Dùng `GET /v1/me/device-sync/group-keys` và model nhận diện theo `conversationId`, `keyId` thay cho danh sách phiên bản `key-sync-versions`. Cập nhật allowlist của token chuyển máy đồng thời với đổi đường dẫn. Rà xung đột giữa đổi máy, thêm người và gửi tin trong bài kiểm thử PostgreSQL.

## 4. Định dạng mật mã và dữ liệu mới

### Một định dạng AES-GCM

Khóa nội dung 16 byte, nonce 12 byte, tag 16 byte. UUID mã hóa thành 16 byte và số nguyên dùng big-endian. Định dạng sau áp dụng chung cho chat riêng và chat nhóm.

```text
AAD chung
UTF8("chatapp|payload") || kind || UUID(conversationId) || UUID(keyId)
|| UUID(senderDeviceId) || fieldsForKind

TEXT       kind=0x01    UUID(clientMessageId)
ATTACHMENT kind=0x02    UUID(clientMessageId) || UUID(attachmentId)
CHUNK      kind=0x03    UUID(attachmentId) || u32(chunkIndex)
```

Ngữ cảnh sau dùng làm `info` của HKDF-SHA-256 và làm AAD khi AES-GCM bọc khóa nhóm.

```text
UTF8("chatapp|group-envelope") || UUID(conversationId) || UUID(keyId)
|| UUID(wrappingDeviceId) || UUID(recipientDeviceId)
```

ECDH P-256 cấp thiết bị tạo bí mật cho khóa bọc. Khóa bọc được dẫn xuất với salt riêng của từng envelope. Bản sao khóa nhóm cục bộ được bảo vệ bằng AES-GCM với khóa trong Android Keystore. Giữ xác thực từng khối, SHA-256 tổng, đối chiếu manifest với gói mô tả và chỉ hoàn tất tệp đã qua kiểm tra. Tin giải mã thất bại hiển thị *Không thể giải mã tin nhắn.* trong bong bóng.

### Cấu trúc PostgreSQL

- Đổi `conversation_key_epochs` thành `conversation_keys`. Gắn loại hội thoại với hàng khóa bằng FK tới hội thoại cùng loại. Đặt chỉ mục duy nhất theo `conversation_id` cho hàng GROUP. DIRECT giữ được nhiều ngữ cảnh `keyId` khi cần cấp khóa ghi mới.
- Dùng FK `(conversation_id, key_id)` cho tin, tệp và con trỏ khóa hội thoại. Ngăn đổi hoặc xóa giá trị đã gán của con trỏ khóa GROUP trong đường ghi thường xuyên. Nhóm chưa có khóa dùng trạng thái con trỏ trống để thay cho cờ `group_key_initialized`. Tính sẵn sàng gửi từ khóa đã gán, tình trạng nhóm và envelope cho thiết bị đang hoạt động.
- Giữ ràng buộc một envelope và một ACK mỗi `(key_id, device_id)`. Giữ sổ nonce duy nhất theo `(key_id, nonce)`. Dùng khóa hàng hội thoại để tuần tự hóa những ghi có thể cạnh tranh, giữ thứ tự lấy khóa liên quan nhất quán với chuyển thiết bị. Phát sự kiện sau khi commit.
- Bỏ `membership_version` khỏi hội thoại, khóa, tin, tệp và thao tác thêm thành viên. Bỏ `joined_membership_version` và `left_membership_version` khỏi thành viên. Thay các điều kiện phiên bản ở lịch sử, preview, tệp và QR bằng kiểm tra thành viên đang hoạt động và phạm vi đúng hội thoại. `sequence_number` tiếp tục dùng cho phân trang và đồng bộ.
- Xóa staging envelope theo `item_id` từng khóa lịch sử. Giữ yêu cầu thêm thành viên, snapshot thiết bị nhận và kết quả commit để xử lý đồng thời và gửi lại. Bỏ `membershipVersion` khỏi DTO, response, input validation, model, manifest và outbox. Chuẩn hóa lỗi trên app về quyền, thiết bị thay đổi hoặc hạn mức, thay cho `MEMBERSHIP_VERSION_STALE`.

### Hạn mức nonce với khóa suốt đời

Giữ nonce ngẫu nhiên do Android sinh và đặt trước trong PostgreSQL. Tin chữ đặt một nonce. Một lượt gửi ảnh/tệp giữ cách đang dùng là đặt một nonce cho mô tả và 25 nonce cho khối. Các nonce đã cấp vẫn chiếm chỗ sau khi gửi lỗi, hủy upload hoặc hết hạn. Một lần gửi lại cùng gói dùng đúng nonce và bản mã đã lưu. Tính duy nhất của nonce áp dụng cho toàn bộ thiết bị và nội dung dùng chung một khóa. [NIST SP 800-38D, mục 8](https://nvlpubs.nist.gov/nistpubs/Legacy/SP/nistspecialpublication800-38d.pdf#page=26)

Đề xuất giữ ngưỡng `2^20` lượt đặt nonce đã có trong dự án. Nếu số nonce còn lại thấp hơn nhu cầu của lượt gửi, backend từ chối lượt đó với `GROUP_NONCE_LIMIT_REACHED`. Một tin chữ vẫn gửi được nếu còn một chỗ. Khi hết chỗ, nhóm chỉ đọc, giữ cùng khóa và `keyId`. Android hiện toast ngắn *Nhóm đã hết hạn mức gửi.* và kết thúc lượt thử. DIRECT tiếp tục dùng luồng hiện hành tạo ngữ cảnh mới khi hết hạn mức. [chat-keys.ts](../backend/src/chat-keys.ts), [ConversationKeyManager.java](../android/app/src/main/java/com/chatapp/android/crypto/ConversationKeyManager.java)

## 5. Cắt chuyển dữ liệu và gỡ định dạng trước

`membershipVersion` hiện được xác thực trong tag GCM và góp phần dẫn xuất khóa bọc nhóm. Xóa cột hay đổi JSON sẽ khiến bản mã và envelope trước cắt chuyển không khớp ngữ cảnh mới, kể cả khi giá trị khóa nội dung giữ nguyên. Một nhóm từng đổi khóa cũng có thể có lịch sử được mã hóa dưới nhiều khóa khác nhau.

**Phương án đề xuất** — Với nhóm đã có khóa, chọn và giữ nguyên một khóa ghi hiện có cho giao thức mới. Lưu trữ riêng toàn bộ lịch sử chat trước cắt chuyển, gồm cả DIRECT do cùng thay đổi AAD. Ứng dụng mới bắt đầu lịch sử ở thời điểm cắt chuyển với cùng hồ sơ nhóm, quan hệ bạn bè và thành viên hiện tại. Bản mã/tệp đã lưu trữ có thể dùng cùng bản sao hệ thống trước cắt chuyển để phục hồi khi cần. Giai đoạn này dùng một định dạng mới duy nhất trong app và API.

1. **Kiểm kê và sao lưu.** Kiểm tra DB đang áp dụng migration nào, nhóm nào đã có một hoặc nhiều khóa, số tin/tệp và số nonce đã cấp. Sử dụng bản sao PostgreSQL và kho tệp để diễn tập. Với môi trường có dữ liệu thật, chỉ cắt chuyển khi đã có bản sao phục hồi được và phương án lưu trữ lịch sử được duyệt.
2. **Chọn khóa nhóm trước khi nâng cấp.** Dùng `active_key_id` nếu đang có. Với nhóm đang dở luồng đổi khóa theo mã hiện tại, đánh dấu để xác minh khóa gán gần nhất và khả năng mở khóa trên một thiết bị vẫn là thành viên. Nếu chưa từng có khóa trong định dạng đang phục vụ, nhóm dùng luồng khởi tạo lần đầu. Nhóm đã từng có khóa mà thiếu thiết bị mở được khóa cần được xử lý trước khi mở ghi. Ứng dụng giữ trạng thái chờ để bảo toàn khóa nhóm.
3. **Chuẩn bị envelope theo định dạng mới.** Trước khi ngừng bản đang chạy, dùng chính app đó để nạp `keyId` đã chọn vào `ConversationKeyStore` trên một thiết bị thành viên có quyền. Kho khóa cục bộ hiện gắn với `deviceId` và `keyId`. Công cụ cắt chuyển một lần chạy trong phạm vi dữ liệu và Keystore của app trên thiết bị đó, lấy khóa từ kho, dùng hàm bọc **định dạng mới** và xuất danh sách envelope cho các thiết bị đang hoạt động. Dữ liệu xuất chỉ gồm envelope, khóa công khai và mã định danh. Xác thực thiết bị chuẩn bị, rà danh sách người nhận và kiểm tra lại snapshot khi nhập. Đây là bước chuẩn bị cho thay đổi AAD. Thao tác thêm thành viên sau cắt chuyển chỉ bọc cho người mới.
4. **Áp dụng migration PostgreSQL mới sau V24.** Dự kiến `V25__single_group_content_key.sql`. Dừng đặt nonce, gửi tin, tải tệp lên, thay đổi thành viên và chuyển máy trong lúc chốt dữ liệu. Ghi bản mã, metadata tệp và envelope cũ sang schema lưu trữ riêng, giữ các khối tệp cũ theo đường dẫn lưu trữ. Chỉ đưa khóa nhóm đã chọn và envelope mới trở lại bảng phục vụ. Giữ `keyId`, số thứ tự hội thoại, khóa công khai và ngữ cảnh ECDH DIRECT đang ghi. Chuyển toàn bộ sổ nonce và bộ đếm đã cấp của mỗi khóa được giữ, kể cả các lượt hết hạn. Làm hết hạn lượt giữ chỗ cũ để gói đang dở chỉ có thể gửi lại bằng định dạng mới và nonce mới. Hủy thao tác thêm thành viên hoặc đổi máy đang dở, rồi áp dụng ràng buộc một khóa mỗi nhóm.
5. **Nâng cấp Room và đổi ứng dụng cùng đợt.** Migration 5→6 bỏ trường phiên bản và làm sạch cache tin, con trỏ đồng bộ, preview chat cũ và outbox cũ. Giữ nhận dạng tài khoản và khóa nhóm được chọn trong kho cục bộ. Backend trả lỗi yêu cầu cập nhật cho payload chat thuộc hợp đồng trước. Thực hiện bước chuẩn bị bên ngoài bản app/backend phục vụ, bỏ các parser và reader cũ, rồi xác minh app mới chỉ mở gói theo AAD mới.
6. **Rollback và phục hồi.** Trước khi mở ghi, có thể quay về bản ứng dụng, backend và ảnh chụp DB/tệp đã kiểm tra. Sau khi đã phát nonce mới, mọi phương án quay lui dùng lại cùng khóa phải bảo toàn hợp của các nonce đã phát trước và sau khi cắt chuyển. Nếu phục hồi từ snapshot mà thiếu sổ nonce đầy đủ của khóa nhóm, giữ nhóm ở chế độ đọc cho tới khi đối chiếu xong. Điều này tránh cấp lại nonce khi dùng cùng khóa.

Khi môi trường thử nghiệm chưa có tin hoặc khóa nhóm, chạy schema mới trực tiếp trên DB sạch. Ở lần mở ghi trên DB có dữ liệu, tiêu chí cắt chuyển là mọi nhóm được giữ khóa đều có đủ envelope mới và số đếm nonce đã được đối chiếu.

## 6. Thứ tự triển khai sau khi duyệt

1. Chốt byte layout, hợp đồng nhóm, mã lỗi hết hạn mức và fixture Android–Node. Ưu tiên fixture thể hiện A, B, C mở cùng khóa nhóm với ba envelope, rồi mã hóa chữ và các khối bằng cùng khóa đó.
2. Thực hiện schema, các kiểm tra khi khởi tạo/đọc/gửi, nonce, thêm/rời nhóm, manifest và chuyển máy ở backend. Đồng bộ DTO, SQL và các điểm kiểm tra quyền trong một lượt thay đổi.
3. Nối lại Android từ lúc tạo nhóm tới gửi, nhận, thêm người, rời, đọc cache, tìm kiếm, mở ảnh/tệp và thông báo. Rà `MainActivity`, `ConversationKeyManager`, `GroupMemberAdditionManager`, `ApiClient`, `MessageNotificationWorker` và `ChatRepository`. Gửi lại tin theo trạng thái outbox thực tế. Lỗi thao tác hiển thị qua toast tiếng Việt hiện có.
4. Chuyển seed, fixture, test và tài liệu sang hợp đồng mới. Rà `membershipVersion`, `membership_version`, `joined_membership_version`, `left_membership_version`, `MEMBERSHIP_VERSION_STALE`, `key-epochs`, `GroupHistoryKey` và các API stage/history cũ. Dấu vết mô tả schema trước chỉ thuộc migration lịch sử, dữ liệu lưu trữ hoặc tài liệu đối chiếu.
5. Kiểm chứng trên PostgreSQL riêng, cài Android thử nghiệm và diễn tập cắt chuyển trên bản sao. Lập biên bản số lượng dữ liệu đã lưu trữ, khóa đã giữ và thiết bị mở được envelope trước khi chạy trên môi trường đích.

## 7. Tiêu chí nghiệm thu

| Luồng | Kiểm chứng cần đạt |
| --- | --- |
| Khởi tạo và ghi | Hai lượt tạo khóa đồng thời để lại một `keyId` GROUP trong DB. Hai Android gửi chữ, ảnh và tệp nhiều khối, khởi động lại và đọc tiếp bằng cùng khóa. |
| Thêm người | Thêm C vào A–B chỉ tạo envelope cho thiết bị C. So sánh trước/sau cho thấy `keyId`, khóa nội dung và envelope của A/B giữ nguyên. C mở khóa và đọc lịch sử đang phục vụ. Commit thiếu, trùng hoặc thừa thiết bị bị từ chối. Đổi máy trong lúc chuẩn bị cần chuẩn bị lại. Hai lượt tranh chỗ cuối cùng chỉ một lượt thành công. |
| Rời và quay lại | Rời nhóm giữ một hàng khóa, `keyId` và envelope người còn lại. Người rời bị từ chối ở API tin, khóa, tệp, đặt nonce và ghi. Lượt upload hoặc đặt chỗ trước khi rời bị vô hiệu. Tham gia lại nhận envelope cho thiết bị đích. |
| Nonce và toàn vẹn | Nhóm gửi đồng thời từ nhiều máy, thử nonce trùng giữa tin và khối tệp, retry nguyên gói, lượt bị hủy và hết hạn. Chạm ngưỡng giữ đúng `keyId` và khóa. Kiểm tra trường hợp còn đủ nonce cho chữ nhưng thiếu cho tệp. Sửa ciphertext, AAD, chỉ số khối hoặc băm tệp bị phát hiện. |
| Đổi máy và chat riêng | QR đếm một khóa mỗi nhóm phù hợp, đòi ACK từ máy đích và chỉ kích hoạt sau khi đủ. Thiết bị mới mở được lịch sử nhóm. Hai tài khoản DIRECT vẫn dẫn xuất cùng AES-128 và gửi/đọc chữ, ảnh, tệp theo định dạng mới, kể cả lúc khởi động lại. |
| Nâng cấp và độ sạch của mã | Cài mới PostgreSQL và nâng cấp DB mô phỏng có nhóm nhiều khóa, tệp, nonce từng dùng và outbox cũ. Xác minh khóa được chọn vẫn mở từ envelope mới, nonce đã dùng bị từ chối, dữ liệu lưu trữ đầy đủ và `membershipVersion` cùng API cũ đã rời đường chạy. |

Chạy build NestJS, các test PostgreSQL nhắm vào nhóm, quyền đọc/ghi, QR, nonce và migration, rồi kiểm thử trên hai phiên Android với cùng backend thử nghiệm. Với Room, kiểm tra schema 5→6 trên bản có cache và tin đợi gửi. Các bước này là tiêu chí cho lượt triển khai.

## 8. Các điểm đã duyệt

1. **Phạm vi xóa trường.** Bỏ `membershipVersion` ở cả GROUP và DIRECT vì chung một định dạng AAD và DTO.
2. **Lịch sử trước cắt chuyển.** Lưu bản mã cũ riêng, app bắt đầu lịch sử theo định dạng mới. Với nhóm đã có khóa, chuẩn bị envelope mới từ khóa nhóm đã lưu trên thiết bị và giữ nguyên giá trị khóa đã chọn.
3. **Quyền đọc và hạn mức.** Thành viên mới đọc được lịch sử đang phục vụ. Người rời bị cắt quyền ở backend. Nhóm chuyển sang chỉ đọc khi dùng hết hạn mức nonce của khóa suốt đời.

## 9. Kết quả kiểm chứng

- Ba hồ sơ Android có Keystore riêng kết nối cùng một backend thử nghiệm. Hai hồ sơ gửi và đọc tin chữ, ảnh JPEG và tệp hai khối sau khi khởi động lại tiến trình, trong cả chat nhóm và chat riêng. Hồ sơ được thêm mở được lịch sử, hai envelope ban đầu giữ nguyên từng byte. Sau khi rời, hồ sơ này bị chặn đọc. Khi được thêm lại, hồ sơ mở được tin gửi trong lúc vắng mặt bằng cùng khóa nhóm.
- Trên PostgreSQL thử nghiệm, hai yêu cầu khởi tạo đồng thời chỉ gán một khóa. Các ca kiểm tra đặt nonce, gửi lại, phân quyền tệp và đổi thiết bị QR đều chạy với schema mới. Room 5→6 đã được kiểm tra trên dữ liệu thử nghiệm có cache và tin chờ gửi.
- Bản mô phỏng V24 có hai khóa cho một nhóm. V25 giữ khóa đang ghi, lưu riêng một gói tin đính kèm cùng metadata và đường dẫn của một khối tệp, giữ hai nonce đã phát, và từ chối cấp lại nonce cũ. Thiết bị nhận mở được envelope mới và nhận đúng khóa AES đã chọn. Công cụ Android cũng đã xuất được danh sách envelope có chữ ký của thiết bị nguồn.
- Kiểm tra HTTP trực tiếp xác nhận các đường dẫn cũ đã gỡ trả 404. API hiện hành trả lỗi yêu cầu cập nhật khi gửi `membershipVersion` trong yêu cầu đặt nonce hoặc trong envelope.

Các phép thử sử dụng cơ sở dữ liệu và thiết bị giả lập riêng. Việc cắt chuyển môi trường đang sử dụng thực hiện theo [quy trình trong backend README](../backend/README.md#chuyển-sang-giao-thức-một-khóa-nhóm).
