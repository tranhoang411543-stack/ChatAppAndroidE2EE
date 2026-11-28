# Kiến trúc v1

## Quyết định

| Concern | Evidence | Label | Quyết định |
| --- | --- | --- | --- |
| Backend runtime | Sáu migration SQL hiện tại và PostgreSQL local | Implemented in source | TypeScript/NestJS chạy trên Node.js; runner tiếp tục áp dụng cùng migration và ghi lịch sử tương thích Flyway trong PostgreSQL qua Docker Compose. |
| Android | User yêu cầu app điện thoại/emulator | Implemented | Java/XML platform widgets, API 31+; một account có thể có nhiều device P-256 active sau khi login bằng password. |
| E2EE | User quy định AES-GCM 128 + ECDH | Implemented | Mỗi payload dùng content key AES-128-GCM mới; ECDH chỉ bọc content key qua HKDF-SHA-256. |
| Group | Owner thêm/xoá thành viên | Implemented | Backend là authority membership; mỗi message/file chứa envelope đúng toàn bộ active member devices, bao gồm sender. |
| Realtime | User yêu cầu chat thời gian thực | Implemented | REST persist/sync, WebSocket báo `message.created` sau commit; Android reconnect khi mở lại app. |
| Profile | User yêu cầu hồ sơ và xác thực liên hệ | Implemented | `/v1/me` giữ thông tin hồ sơ và trạng thái email/phone. Danh sách tìm kiếm không trả ngày sinh hoặc giới tính; người đã xác thực có thể xem hai trường này khi mở một kết quả tìm kiếm phù hợp hoặc một bạn bè/lời mời đang chờ. |
| Device session | User yêu cầu logout device khác | Implemented | `/v1/me/devices` chỉ liệt kê device có refresh session còn hạn; owner có thể revoke session của device khác, nhưng không xoá key trong Keystore từ xa. |

## Trust boundary

```text
Android sender                         TypeScript backend                  Android recipient
private ECDH key                       public keys                          private ECDH key
AES encrypt payload   ciphertext  ->  PostgreSQL/storage  ->  ciphertext   AES decrypt payload
wrap key per recipient                 websocket event                      unwrap recipient envelope
```

Backend không giải mã payload hoặc file. Backend vẫn có quyền xác thực tài khoản,
kiểm tra ownership/membership, giới hạn kích thước, chống gửi trùng và định tuyến.

## Thêm thành viên vào nhóm

- Mọi thành viên đang hoạt động đều có thể thêm bạn bè đã kết bạn vào nhóm; Android chỉ cho chọn trong số chỗ còn trống, với tối đa 100 thành viên tính cả chủ nhóm.
- `POST /v1/conversations/{id}/member-additions` kiểm tra tư cách thành viên của người thêm, quan hệ bạn bè, thiết bị đang hoạt động và sức chứa. Thao tác chờ hết hạn sau một giờ; backend dọn các thao tác hết hạn ở lần bắt đầu thêm thành viên kế tiếp. Thành viên mới chưa thấy nhóm trong giai đoạn chuẩn bị.
- Android xác minh public key từng thiết bị mới theo chữ ký và fingerprint đã ghim. Với mỗi thiết bị, ứng dụng dùng private ECDH của thiết bị người thêm cùng public ECDH của thiết bị nhận để bọc khóa nhóm. Các khóa nội dung của tin nhắn/tệp lịch sử dạng cũ cũng được mở bằng thiết bị người thêm rồi bọc lại cho thiết bị mới.
- Android gửi các envelope đã mã hóa theo từng đợt. Chỉ khi đã đủ envelope, backend mới commit việc thêm thành viên và các envelope trong cùng một transaction; sau commit, backend phát sự kiện báo thay đổi thành viên. Backend không nhận private key hay khóa nội dung dạng rõ.
- Luồng thêm giữ nguyên `membershipVersion` và khóa gốc hiện tại, đồng thời cấp các khóa lịch sử đã bọc; vì vậy thành viên mới đọc được lịch sử hiện có. Đây là thao tác thêm, chưa phải luồng thu hồi thành viên/đổi epoch. Khi họ online hoặc đồng bộ lại, Android nhận sự kiện hoặc tự đồng bộ danh sách nhóm rồi tải envelope dành cho thiết bị của mình để giải mã cục bộ.

## Đăng ký và khóa thiết bị đầu tiên

- Android dùng `POST /v1/auth/registration/start` để lưu thông tin đăng ký tạm và đưa OTP vào outbox. Dữ liệu tạm nằm trong `pending_registrations`; chưa có tài khoản trong `user_accounts` và chưa tạo khóa thiết bị. Có thể bắt đầu lượt khác với cùng email khi chưa xác thực.
- `POST /v1/auth/registration/confirm` kiểm tra OTP và tạo tài khoản `ACTIVE` trong một transaction. Phản hồi chứa thông tin thiết lập có thời hạn 10 phút, chỉ cho phép đăng ký thiết bị đầu tiên; nó không phải phiên đăng nhập. Một OTP hợp lệ còn hạn có thể được xác nhận lại nếu phản hồi đầu tiên bị mất.
- Sau phản hồi OTP, Android tạo cặp khóa thiết bị, rồi gửi public bundle có chữ ký tới `POST /v1/auth/registration/device`. Backend khóa bản ghi tài khoản, kiểm tra chữ ký và chỉ chấp nhận một thiết bị đầu tiên. Gửi lại đúng bộ khóa là thao tác an toàn; bộ khóa khác không được thay thế bộ đã đăng ký. Khóa ECDH cấp tài khoản tiếp tục được tạo và đăng ký theo luồng đăng nhập hiện tại.
- Android lưu mã thiết lập sau OTP dưới dạng mã hóa bằng Android Keystore để tiếp tục sau khi ứng dụng bị tắt; khi hết hạn có thể xin lại OTP. Lượt chưa xác thực được dọn sau một ngày không hoạt động; lượt đã hoàn tất được dọn sau 30 ngày. Các tài khoản cũ ở trạng thái `PENDING_EMAIL_VERIFICATION` vẫn có thể đăng ký lại email và chỉ thay thế thiết bị chờ sau OTP hợp lệ.
- API đăng ký cũ vẫn được giữ cho client cũ; Android mới dùng các endpoint `registration/*`. Triển khai backend và các migration V20–V21 trước Android mới.

## Invariants

1. Private key không rời Android Keystore.
2. Message chỉ được persist khi sender còn là member active.
3. Tập `recipientDeviceId` trong envelopes phải bằng chính xác tập device active của mọi member, bao gồm sender để sender đọc lại history sau process restart.
4. `clientMessageId` là idempotency key duy nhất theo sender device.
5. WebSocket event chỉ phát sau database commit.
6. Attachment ciphertext chỉ tải được bởi member active của conversation.
7. Thành viên đang hoạt động có thể thêm bạn bè; chỉ chủ nhóm có thể đóng nhóm. Endpoint thêm/xóa thành viên cũ không được sử dụng cho luồng thêm có bọc khóa.
8. Android pin public-device fingerprint theo Trust-On-First-Use (TOFU) và dừng gửi nếu fingerprint đã pin bị thay đổi.
9. Thiết bị mới của một thành viên hiện tại chỉ nhận envelope của nội dung được gửi sau khi thiết bị đã active; backend không tự tạo lại envelope lịch sử. Khi thành viên thêm một người bạn mới, thiết bị của người thêm có thể chủ động bọc lại khóa lịch sử mà nó giải mã được cho thành viên mới theo quy trình ở trên.
10. Email, số điện thoại và giới thiệu không được trả trong kết quả tìm người. Ngày sinh và giới tính chỉ được trả theo yêu cầu cho từng kết quả tìm kiếm phù hợp hoặc người có quan hệ `ACCEPTED`/`PENDING`, với caller đã xác thực; tài khoản bị chặn không xuất hiện trong tìm kiếm hoặc hồ sơ tìm kiếm/liên hệ.
