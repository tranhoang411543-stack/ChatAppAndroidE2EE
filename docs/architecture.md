# Kiến trúc v1

## Quyết định

| Concern | Evidence | Label | Quyết định |
| --- | --- | --- | --- |
| Backend runtime | Sáu migration SQL hiện tại và PostgreSQL local | Implemented in source | TypeScript/NestJS chạy trên Node.js; runner tiếp tục áp dụng cùng migration và ghi lịch sử tương thích Flyway trong PostgreSQL qua Docker Compose. |
| Android | User yêu cầu app điện thoại/emulator | Implemented | Java/XML platform widgets, API 31+; một account có thể có nhiều device P-256 active sau khi login bằng password. |
| E2EE | User quy định AES-GCM 128 + ECDH | Implemented | Mỗi payload dùng content key AES-128-GCM mới; ECDH chỉ bọc content key qua HKDF-SHA-256. |
| Group | Owner thêm/xoá thành viên | Implemented | Backend là authority membership; mỗi message/file chứa envelope đúng toàn bộ active member devices, bao gồm sender. |
| Realtime | User yêu cầu chat thời gian thực | Implemented | REST persist/sync, WebSocket báo `message.created` sau commit; Android reconnect khi mở lại app. |
| Profile | User yêu cầu hồ sơ và xác thực liên hệ | Implemented | `/v1/me` giữ private bio/ngày sinh/giới tính, trạng thái email/phone và avatar JPEG tối đa 512 KiB. Các giá trị này không xuất hiện trong tìm user công khai. |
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

## Invariants

1. Private key không rời Android Keystore.
2. Message chỉ được persist khi sender còn là member active.
3. Tập `recipientDeviceId` trong envelopes phải bằng chính xác tập device active của mọi member, bao gồm sender để sender đọc lại history sau process restart.
4. `clientMessageId` là idempotency key duy nhất theo sender device.
5. WebSocket event chỉ phát sau database commit.
6. Attachment ciphertext chỉ tải được bởi member active của conversation.
7. Owner là authority duy nhất của add/remove/close group.
8. Android pin public-device fingerprint theo Trust-On-First-Use (TOFU) và dừng gửi nếu fingerprint đã pin bị thay đổi.
9. Device mới chỉ nhận envelope của message/tệp được gửi sau khi device đã active; backend không có cách tạo lại envelope cho lịch sử cũ vì không có plaintext/content key.
10. Profile riêng tư không được đưa vào API public search. Avatar chỉ trả về khi caller đã xác thực là chính chủ.
