# Kịch bản demo đồ án local

## Chuẩn bị

1. Khởi động PostgreSQL bằng Docker Compose theo `README.md`; bảo đảm Gmail SMTP được
   cấu hình trong `.env`.
2. Chạy backend và chờ Flyway hoàn thành mọi migration đến `V5__six_digit_password_reset_codes.sql`.
3. Mở ít nhất hai Android emulator/AVD API 31+. Có thể dùng device thứ ba để minh hoạ
   cùng một account đăng nhập trên hai device.
4. Cài debug APK cho cả hai emulator. Debug build gọi backend của máy host qua
   `http://10.0.2.2:8080`; không dùng URL này cho release.

## Luồng nên trình bày

1. **Đăng ký:** tạo hai account. Chỉ ra device ID/fingerprint trên màn hình và giải
   thích private ECDH key ở Android Keystore, backend chỉ nhận public bundle.
2. **Bạn bè:** tìm `@username`, gửi lời mời và accept ở emulator còn lại.
3. **Chat riêng:** tạo chat, mở mục `Khoá` để so sánh fingerprint, gửi text. Bên
   nhận nhận WebSocket event rồi tải ciphertext qua REST và giải mã cục bộ.
4. **Nhóm:** tạo nhóm, thêm người, gửi tin; xoá người rồi gửi tin mới. Nhấn mạnh
   `membershipVersion` thay đổi nên member mới không có envelope của tin cũ và
   member bị xoá không có envelope của tin mới.
5. **Tệp/ảnh:** chọn tệp từ library hoặc chụp ảnh. App tạo file key AES-128 riêng,
   encrypt chunk trước upload, bọc file key cho từng member device, rồi gửi metadata
   tên/MIME bên trong attachment message đã mã hoá. Người nhận chạm vào tệp để tải
   ciphertext, kiểm hash/GCM và giải mã vào vùng lưu trữ riêng của app.
6. **Profile và device:** cập nhật giới thiệu, ngày sinh, giới tính và avatar; chỉ ra email/phone đã xác thực. Đăng nhập cùng account trên device thứ ba, mở Profile để thấy danh sách session và đăng xuất device khác. Giải thích device mới chỉ đọc tin/tệp được gửi sau khi nó có envelope.
7. **Mật khẩu:** đổi password trong profile; dùng quên mật khẩu và nhận mã 6 số qua
   email. Nhấn mạnh reset không khôi phục private key hay history E2EE đã mất.

## Điều cần kiểm tra trước khi trình bày

- Backend log không có plaintext, password, raw token, file name hoặc ciphertext body.
- PostgreSQL chỉ có ciphertext/nonces/envelopes/public keys/metadata định tuyến.
- OTP email dùng tài khoản SMTP đã cấu hình; không đưa App Password vào log hoặc source control.
- Nếu Android báo fingerprint đã thay đổi, dừng gửi và so sánh fingerprint thủ công.
- Avatar/profile chỉ là dữ liệu riêng tư đã xác thực, không phải nội dung chat E2EE; không khẳng định backend không thể đọc avatar JPEG.
- Không tuyên bố Signal/Double Ratchet hoặc forward secrecy; protocol v1 chưa cung cấp chúng.
