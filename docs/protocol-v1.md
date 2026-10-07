# E2EE protocol v1

## Không phải Signal Double Ratchet

Protocol này là E2EE cho đồ án local. Nó không tuyên bố forward secrecy hoặc key
transparency ở mức Signal. Không được tự thêm ratchet tùy biến; nếu cần nâng cấp,
dùng protocol/library được audit riêng.

## Device key bundle

Mỗi Android device tạo trong Android Keystore:

- P-256 ECDH agreement key pair.
- P-256 signing key pair.
- Public key bundle có `deviceId`, `keyVersion`, agreement public key, signing public
  key và chữ ký.

Backend chỉ lưu public portion.

## Message packet

1. Sender sinh AES-128 content key ngẫu nhiên và AES-GCM nonce 96-bit.
2. Sender mã hóa plaintext với AAD canonical gồm protocol version, conversation ID,
   sender device ID, client message ID, membership version và packet kind.
3. Với mỗi active member device (bao gồm device của sender), sender sinh P-256
   ephemeral key pair mới. Envelope của sender giúp app giải mã lại chính tin đã
   gửi sau khi process khởi động lại; backend vẫn chỉ có ciphertext và wrapped key.
4. Sender ECDH ephemeral private key với agreement public key của recipient.
5. `sharedSecret` đi qua HKDF-SHA-256 với label/protocol context để tạo wrapping key.
6. Sender AES-GCM bọc content key thành recipient envelope.
7. Backend persist ciphertext + envelope; recipient tạo lại wrapping key bằng ECDH
   private key và sender ephemeral public key để mở envelope.

## Group behaviour

Không dùng AES group key sống lâu trong v1. Mỗi message có content key mới và envelope
cho từng active member device. Membership version thay đổi khi owner thêm/xóa member.
Người mới không có envelope của message cũ; người bị remove không nhận envelope mới.

## Attachment behaviour

Một file có file key AES-128 riêng, ciphertext được chia chunk 1 MiB. Mỗi chunk có nonce
riêng. File key được bọc cho từng recipient device. Tên file, caption và MIME riêng tư
được đặt trong encrypted payload, không phải plaintext database metadata.

Mỗi ciphertext chunk bắt đầu bằng nonce 96-bit của chính chunk, theo sau là phần
AES-GCM ciphertext/tag. Recipient lấy manifest attachment (chỉ khi còn được phép xem
lịch sử), mở file-key envelope của chính device, tải các chunk rồi kiểm chứng GCM và
SHA-256 ciphertext tổng trước khi giải mã/sử dụng file.
