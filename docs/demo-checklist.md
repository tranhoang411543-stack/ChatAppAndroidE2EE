# Kịch bản demo đồ án local

## Chuẩn bị

1. Khởi động PostgreSQL bằng Docker Compose theo `README.md`; bảo đảm Gmail SMTP được
   cấu hình trong `.env`.
2. Chạy backend và chờ hoàn thành migration `V25__single_group_content_key.sql`. Với DB có lịch sử, dùng bản sao dành cho demo.
3. Mở hai AVD Android API 31+ cho hai tài khoản. Dùng AVD thứ ba nếu cần minh họa chuyển thiết bị qua QR.
4. Cài debug APK cho cả hai emulator. Debug build gọi backend của máy host qua
   `http://10.0.2.2:8080`; không dùng URL này cho release.

## Luồng nên trình bày

1. **Đăng ký:** tạo hai account. Chỉ ra device ID/fingerprint trên màn hình và giải
   thích private ECDH key ở Android Keystore, backend chỉ nhận public bundle.
2. **Bạn bè:** tìm `@username`, gửi lời mời và accept ở emulator còn lại.
3. **Chat riêng.** Gửi tin từ A sang B và trả lời từ B, rồi mở lại ứng dụng để đọc lịch sử. Hai phía dẫn xuất cùng khóa từ ECDH, salt và `keyId` của hội thoại.
4. **Nhóm.** Tạo nhóm, gửi tin và thêm bạn. Người mới đọc phần lịch sử đã được cấp khóa. Thử rời nhóm rồi gửi tin mới từ thành viên còn lại. Đối chiếu cùng keyId và quyền đọc tin của người đã rời.
5. **Tệp và ảnh.** Chọn ảnh hoặc tệp, mở ở máy nhận. Các khối và gói mô tả dùng cùng khóa hội thoại, mỗi khối có nonce riêng. Ứng dụng kiểm tra GCM, SHA-256 và kích thước trước khi hoàn tất tệp.
6. **Hồ sơ và thiết bị.** Cập nhật hồ sơ và thử chuyển tài khoản sang máy thứ ba bằng QR. Sau chuyển, máy mới dẫn xuất lại khóa chat riêng từ khóa tài khoản và mở khóa nhóm đã được bọc cho nó.
7. **Mật khẩu:** đổi password trong profile; dùng quên mật khẩu và nhận mã 6 số qua
   email. Nhấn mạnh reset không khôi phục private key hay history E2EE đã mất.

## Điều cần kiểm tra trước khi trình bày

- Backend log không có plaintext, password, raw token, file name hoặc ciphertext body.
- PostgreSQL chỉ có ciphertext/nonces/envelopes/public keys/metadata định tuyến.
- OTP email dùng tài khoản SMTP đã cấu hình; không đưa App Password vào log hoặc source control.
- Nếu Android báo fingerprint đã thay đổi, dừng gửi và so sánh fingerprint thủ công.
- Avatar/profile chỉ là dữ liệu riêng tư đã xác thực, không phải nội dung chat E2EE; không khẳng định backend không thể đọc avatar JPEG.
- Mô tả ECDH dài hạn, AES-GCM và giới hạn với lịch sử khi khóa riêng tài khoản bị lộ.
