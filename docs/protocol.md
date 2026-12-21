# Giao thức mã hóa chat

Chat riêng và chat nhóm dùng cùng định dạng AES-128-GCM cho tin nhắn, ảnh và tệp. Mỗi hội thoại có một khóa ghi hiện hành, được nhận diện bằng `keyId`. Hai chiều gửi và mọi loại nội dung dùng chung khóa đó. Khi đọc lịch sử, Android lấy khóa gắn với `keyId` của gói cần đọc.

## Khóa chat riêng

1. Mỗi tài khoản có một cặp ECDH P-256. Android bảo vệ khóa riêng cấp tài khoản bằng khóa trong Keystore. Backend lưu khóa công khai và chứng nhận do thiết bị ký.
2. Khi mở hoặc gửi vào chat riêng, Android gọi `POST /v1/conversations/{id}/direct-key`. Backend kiểm tra quan hệ bạn bè và tạo hoặc trả ngữ cảnh ghi hiện có trong một giao dịch. Ngữ cảnh gồm ID hội thoại, `keyId`, salt ngẫu nhiên công khai 32 byte và hai chứng nhận đã lưu. Hai phía khởi tạo đồng thời nhận cùng ngữ cảnh.
3. A dùng khóa riêng của A với khóa công khai của B. B dùng khóa riêng của B với khóa công khai của A. Sau khi kiểm tra chứng nhận, đối chiếu khóa cục bộ và ghim fingerprint của bạn chat, hai máy dẫn xuất cùng 16 byte bằng HKDF-SHA-256.

```text
Z = ECDH(privateAccountA, publicAccountB) = ECDH(privateAccountB, publicAccountA)

info = UTF8("chatapp|direct-content-key") || UUID(conversationId) || UUID(keyId)
       || UUID(userLow)  || SHA256(publicKeyLowSPKI)
       || UUID(userHigh) || SHA256(publicKeyHighSPKI)

K = HKDF-SHA-256(Z, publicSalt, info, 16)
```

Hai tài khoản được sắp theo byte UUID không dấu. Android có thể lưu ngữ cảnh công khai đã xác minh để dẫn xuất lại khóa khi đọc cache sau khi khởi động. Backend phục vụ ngữ cảnh lịch sử qua `GET /v1/conversations/{id}/keys/{keyId}`. Chat riêng dùng ngữ cảnh công khai này khi đọc, kể cả trên thiết bị mới đã nhận khóa tài khoản qua QR. [ConversationKeyManager.java](../android/app/src/main/java/com/chatapp/android/crypto/ConversationKeyManager.java), [chat-keys.ts](../backend/src/chat-keys.ts)

## Khóa chat nhóm

Khi nhóm chưa có khóa, thiết bị chủ nhóm sinh một khóa 16 byte ngẫu nhiên và gán một `keyId` suốt vòng đời nhóm. Thiết bị tạo một envelope cho mỗi thiết bị đang hoạt động của các thành viên, gồm cả thiết bị của mình. Android kiểm tra chữ ký và fingerprint của thiết bị trước khi bọc hoặc mở khóa. Khóa bọc được dẫn xuất bằng HKDF-SHA-256 từ ECDH giữa hai khóa thiết bị, dùng salt riêng và chuỗi ngữ cảnh làm `info`. Cùng chuỗi là AAD của AES-GCM khi bọc khóa.

```text
UTF8("chatapp|group-envelope") || UUID(conversationId) || UUID(keyId)
|| UUID(wrappingDeviceId) || UUID(recipientDeviceId)
```

Khi thêm bạn, thiết bị người thêm bọc khóa nhóm hiện có cho đúng các thiết bị của người mới. API commit ghi thành viên và envelope trong cùng giao dịch. Người mới dùng khóa đó để mở lịch sử đang phục vụ của nhóm. Khi thành viên rời, backend thu hồi quyền đọc, quyền gửi và envelope cấp cho họ. Những người còn lại tiếp tục dùng khóa nhóm. Luồng chuyển thiết bị qua QR bọc một khóa cho mỗi nhóm của tài khoản, rồi máy đích mở và xác nhận theo `keyId`. [group-additions.ts](../backend/src/group-additions.ts), [profiles.ts](../backend/src/profiles.ts)

## Định dạng nội dung

Mỗi lần AES-GCM dùng nonce 12 byte và tag 16 byte. AAD chung được mã hóa theo thứ tự cố định sau.

```text
UTF8("chatapp|payload") || kind || UUID(conversationId) || UUID(keyId)
|| UUID(senderDeviceId) || fieldsForKind
```

UUID chiếm 16 byte. Số nguyên được ghi theo thứ tự big-endian. JSON truyền nonce và bản mã bằng Base64URL không padding.

| Loại gói | Byte loại | Phần AAD bổ sung | Dữ liệu được mã hóa |
| --- | --- | --- | --- |
| Tin chữ | `0x01` | `clientMessageId` | Văn bản UTF-8 |
| Tin mô tả tệp | `0x02` | `clientMessageId`, `attachmentId` | ID, tên, MIME, kích thước gốc, số khối và SHA-256 tổng |
| Khối ảnh/tệp | `0x03` | `attachmentId`, `chunkIndex` 4 byte | Dữ liệu nhị phân của khối. Truyền nonce, bản mã và tag theo thứ tự đó. |
| Ngữ cảnh của tin nhắn | `0x04` | `clientMessageId`, nonce của gói tin chính | JSON chứa trích dẫn phản hồi hoặc dấu chuyển tiếp. |
| Cảm xúc | `0x05` | `clientMessageId` của thao tác, `messageId` được thả cảm xúc | Một byte. `0` là bỏ cảm xúc, `1` đến `6` lần lượt là tim, thích, haha, ngạc nhiên, khóc và giận. |

Android đặt nonce qua `POST /v1/conversations/{id}/nonces` trước khi mã hóa. Một tin chữ đặt một nonce. Một lượt đính kèm đặt 26 nonce, gồm một cho gói mô tả và tối đa 25 cho các khối. Backend kiểm tra quyền ghi, khóa hiện hành, thiết bị và đối tượng nhận nonce. Ràng buộc `(keyId, nonce)` ngăn dùng trùng xuyên cả hai phía, tin và tệp. Lượt đặt chỗ hết hạn sau một ngày và nonce đã cấp vẫn được giữ để ngăn cấp lại. Gửi lại dùng nguyên gói đã mã hóa. Hạn mức 2^20 được tính theo lượt đặt nonce của cả cuộc trò chuyện. Khi hết hạn mức, chat riêng tạo khóa ghi mới. Chat nhóm dừng gửi mới và giữ khóa để đọc lịch sử. [MessageCrypto.java](../android/app/src/main/java/com/chatapp/android/crypto/MessageCrypto.java), [chat-keys.ts](../backend/src/chat-keys.ts)

Tin có trích dẫn hoặc dấu chuyển tiếp đặt thêm một nonce cuối lượt đặt chỗ và gửi cặp `contextNonce`, `contextCiphertext` đi kèm gói chính. Gói chính vẫn dùng định dạng tin chữ hoặc mô tả tệp. Khi chuyển tiếp, Android mã hóa lại nội dung với khóa của cuộc trò chuyện đích.

Lượt đặt nonce cho cảm xúc gồm một nonce và `reactionMessageId` để gắn thao tác vào đúng tin. Backend lưu một bản mã cảm xúc cho mỗi người trên mỗi tin. Sau khi ghi, WebSocket báo ID tin thay đổi để các thiết bị đang mở cuộc trò chuyện tải trạng thái qua REST. Migration V26 thêm các trường và bảng lưu mới.

Backend kiểm tra SHA-256 từng khối và toàn bộ dãy bản mã trước khi xác nhận tải lên hoàn tất. Android chỉ mở tệp từ gói mô tả đã xác thực, đối chiếu manifest với gói mô tả, xác thực GCM từng khối, kiểm tra băm tổng và kích thước gốc rồi mới hoàn tất tệp tải xuống. [AttachmentCrypto.java](../android/app/src/main/java/com/chatapp/android/crypto/AttachmentCrypto.java), [AttachmentDownloader.java](../android/app/src/main/java/com/chatapp/android/storage/AttachmentDownloader.java)

## Các giới hạn

Khóa riêng cấp tài khoản là khóa dài hạn. Nếu khóa này bị lộ, người có khóa và các ngữ cảnh công khai đã ghi có thể dẫn xuất lại khóa chat riêng tương ứng. Bên đã sao chép khóa riêng vẫn có thể dẫn xuất khi có ngữ cảnh phù hợp, kể cả sau khi hệ thống thu hồi thiết bị. Thành viên đã rời nhóm vẫn có thể giải mã tin mới nếu giữ khóa nhóm và lấy được bản mã qua nguồn khác. Đối chiếu fingerprint giúp xác minh danh tính ở lần kết nối đầu tiên. [Threat model](threat-model.md)
