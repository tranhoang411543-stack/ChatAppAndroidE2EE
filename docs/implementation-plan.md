# Kế hoạch triển khai và trạng thái v1

> Kế hoạch khởi tạo dự án. Thiết kế mã hóa hiện hành nằm trong [giao thức chung](protocol.md).

## Pha 1 — Nền tảng local và dữ liệu: hoàn thành trong source

- Docker Compose cho PostgreSQL 17 và Mailpit local.
- NestJS migration runner áp dụng SQL hiện có để tạo account, device, session, friendship, conversation,
  membership, encrypted message, key envelope, encrypted attachment/chunk và profile avatar riêng tư.
- Không có plaintext message/file name/MIME trong schema attachment.

## Pha 2 — Account, profile và quan hệ bạn bè: hoàn thành trong source

- Register/login với opaque access token ngắn hạn và rotating refresh token; login bằng email hoặc phone đã xác thực.
- Argon2id password hash; forgot/reset password có token hash, TTL và rate limit.
- Profile sửa tên hiển thị, giới thiệu ngắn, ngày sinh, giới tính, avatar; hiển thị trạng thái xác thực email/phone. Các dữ liệu này là riêng tư và không có trong public search.
- Một account có thể tạo nhiều device active sau khi password đúng và bundle P-256 có chữ ký được xác minh. Profile chỉ liệt kê device có refresh session còn hạn và cho phép revoke session của device khác.
- Đổi mật khẩu, tìm user, gửi/accept/reject/cancel/block lời mời.

## Pha 3 — E2EE, private/group chat và tệp: hoàn thành trong source

- Android Keystore giữ P-256 agreement/signing private keys.
- Backend xác minh public key bundle P-256 và chữ ký trước khi lưu.
- AES-GCM-128 per-message/per-file key; ECDH ephemeral + HKDF-SHA-256 bọc key cho
  từng active member device, gồm sender.
- Group owner thay đổi membership version khi thêm/xoá; backend bắt tập envelope
  chính xác theo member/device hiện tại.
- Tệp được chunk, hash, upload ciphertext; manifest chỉ trả file-key envelope của
  đúng device được phép; app xác minh hash/GCM trước khi ghi file đã giải mã.

## Pha 4 — Trải nghiệm Android và realtime: hoàn thành trong source

- Java/XML UI tiếng Việt: account, bạn bè, profile riêng tư, quản lý device session, chat, group management, gallery,
  file picker, camera và tải tệp.
- WebSocket chỉ phát event ID sau commit; client gọi REST để lấy ciphertext.
- TOFU pin fingerprint và màn hình `Khoá` để đối chiếu fingerprint ngoài băng.

## Pha 5 — Chạy demo trên máy: cần môi trường local đang hoạt động

1. Docker daemon phải chạy để khởi động PostgreSQL/Mailpit.
2. Cần tạo ít nhất hai AVD API 31+ trong Android Studio để demo hai account.
3. Chạy migration, đăng ký hai account, sau đó theo [demo-checklist.md](demo-checklist.md).

## Sau v1 (không được tự tuyên bố đã có)

- Device unlink có xoá key từ xa, chuyển history sang device mới hoặc recovery E2EE. v1 chỉ tạo device mới bằng password và không thể bọc lại key cho history cũ.
- QR safety-number verification/key transparency thay TOFU.
- Signal Double Ratchet / forward secrecy được audit thay vì tự triển khai.
- Background worker retry, quota/cleanup attachment bị bỏ dở, notification push,
  pagination và test E2E bằng emulator + PostgreSQL thật.
