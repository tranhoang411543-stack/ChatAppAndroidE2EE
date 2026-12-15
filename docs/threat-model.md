# Threat model

## Bảo vệ trước

- Người đọc trực tiếp PostgreSQL hoặc thư mục encrypted attachment storage.
- Backend bình thường không có private key nên không đọc được content/chat/file.
- Ciphertext, nonce hoặc AAD bị sửa: AES-GCM phải từ chối giải mã.
- Yêu cầu đọc và ghi qua backend của tài khoản ngoài hội thoại, gồm người đã rời nhóm, bị từ chối.
- Message retry gây duplicate persisted message.

## Không bảo vệ hoàn toàn trước

- Endpoint Android đã bị compromise khi plaintext đang hiển thị.
- Recipient chụp màn hình hoặc sao chép file sau khi giải mã.
- Metadata: người gửi/nhận, thời điểm và kích thước ciphertext.
- Backend độc hại thay public key của contact trước khi người dùng xác minh fingerprint.
- Mất Android Keystore/private key: password reset không giải mã lại history cũ.
- Avatar, giới thiệu ngắn, ngày sinh và giới tính không được E2EE. Chúng là profile riêng tư có xác thực, nhưng backend vẫn lưu/truy cập được avatar JPEG và các trường profile này.
- Nếu khóa riêng cấp tài khoản bị lộ, người có khóa và ngữ cảnh công khai đã lưu có thể dẫn xuất khóa lịch sử chat riêng. Giao thức dùng ECDH dài hạn nên thiếu forward secrecy.
- Nếu một khóa AES hội thoại bị lộ, dữ liệu chữ, ảnh và tệp dùng cùng `keyId` đều bị ảnh hưởng.
- Người từng ở nhóm có thể đã sao chép khóa nội dung. Với bản mã lấy từ nguồn khác, họ có thể mở cả tin được gửi sau khi rời nhóm.

## Biện pháp bảo vệ

- Android pin fingerprint theo Trust-On-First-Use (TOFU), hiển thị fingerprint để
  người dùng đối chiếu ngoài băng, và dừng gửi khi fingerprint đã pin bị thay đổi.
- Khóa thiết bị nằm trong Android Keystore. Khóa riêng cấp tài khoản được mã hóa khi lưu và khi chuyển qua QR.
- Backend ghi nhận mỗi nonce của khóa hội thoại trước khi Android mã hóa. Tin, tệp và cả hai chiều gửi chia sẻ cùng ràng buộc chống trùng.
- Argon2id cho password hash; mã đặt lại mật khẩu được HMAC bằng pepper, giới hạn năm lần nhập và chỉ lưu hash phía server; bearer token chỉ lưu hash.
- Token ngắn hạn + rotating refresh token, revoke session khi đổi/reset password.
- Profile chỉ liệt kê device có refresh session còn hạn; owner có thể revoke session device khác. Thu hồi session không xoá Keystore/private key ngoài băng trên device đó.
- Rate limit và generic response cho forgot-password để tránh account enumeration.
- No plaintext content in logs, no public attachment URL, no server-side content search.
