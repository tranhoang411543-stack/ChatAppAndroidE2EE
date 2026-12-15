# ChatAppAndroid

Ứng dụng nhắn tin thời gian thực chạy local cho đồ án Lập trình Android nâng cao.

## Phạm vi

- Android client: Java/XML platform widgets, API 31 trở lên.
- Backend: TypeScript, NestJS, Node.js 20.19 trở lên, PostgreSQL.
- Realtime: WebSocket dùng cho thông báo sự kiện; REST là nguồn đồng bộ chính.
- E2EE dùng P-256 ECDH, HKDF-SHA-256 và AES-128-GCM. Chat riêng dẫn xuất khóa chung từ cặp khóa tài khoản của hai bên. Mỗi nhóm tạo một khóa ngẫu nhiên suốt vòng đời và cấp một envelope cho mỗi thiết bị thành viên. Tin nhắn, ảnh và tệp dùng cùng định dạng và khóa hội thoại.
- Backend lưu bản mã, nonce, khóa công khai, envelope khóa nhóm và dữ liệu định tuyến.
- Mỗi tài khoản có một thiết bị đang hoạt động. Chuyển thiết bị bằng QR mang theo khóa riêng cấp tài khoản đã bọc và các khóa nhóm đã bọc cho máy mới.
- Profile riêng tư cho phép sửa tên hiển thị, giới thiệu ngắn, ngày sinh, giới tính, avatar; hiển thị rõ trạng thái xác thực email/số điện thoại. Ngày sinh, giới tính, bio và avatar không nằm trong API tìm user công khai.
- Avatar là JPEG riêng tư tối đa 512 KiB, được lưu ở bảng profile riêng và chỉ có endpoint đã xác thực của chính chủ; nó không phải ciphertext chat/tệp E2EE.
- Màn hình Profile liệt kê các device còn phiên refresh hợp lệ và có thể thu hồi phiên của device khác. Thao tác đó không xoá private key đang nằm trong Android Keystore của device từ xa.

## Cấu trúc

```text
android/   Android client
backend/   NestJS API TypeScript, pnpm config, local env và PostgreSQL Compose
docs/      Giao thức, threat model, API và demo checklist
```

## Chuẩn bị local

1. Sao chép `backend/.env.example` thành `backend/.env`, thay mật khẩu PostgreSQL local
   và điền tài khoản Gmail cùng Google App Password vào `CHATAPP_SMTP_USERNAME` và
   `CHATAPP_SMTP_PASSWORD`. App Password cần bật Xác minh 2 bước và lưu liền 16 ký tự,
   bỏ các dấu cách phân nhóm. File `backend/.env` đã được Git bỏ qua.
   Cấu hình mặc định xuất PostgreSQL của container tại `localhost:5434`, để không đụng
   các PostgreSQL đang chạy sẵn ở các cổng local khác trên máy này.
2. Cài Node.js 20.19 trở lên, pnpm 11 và Docker Desktop; mở Docker Desktop và chờ Docker Engine sẵn sàng.
3. Từ thư mục gốc project, mở PowerShell rồi chạy:

   ```powershell
   Set-Location .\backend
   pnpm install
   pnpm run start:dev
   ```

   `start:dev` đọc `backend/.env`, khởi động PostgreSQL qua
   `backend/infra/docker-compose.yml`, chờ database sẵn sàng, rồi chạy NestJS watch mode.
   Biến kết nối được thiết lập tạm cho tiến trình backend; password không được in ra log
   hoặc ghi vào Windows Environment Variables. Khi database đã chạy sẵn, có thể gọi trực tiếp
   `.\backend\run-backend.ps1 -SkipInfrastructure`.

   Để chỉ kiểm tra cấu hình mà không khởi động service, dùng
   `.\backend\run-backend.ps1 -CheckOnly`. Nếu backend đang chạy ở cổng 8080, nhấn
   `Ctrl+C` ở terminal cũ trước khi chạy lại; launcher sẽ báo cổng đang được sử dụng.

4. OTP đăng ký và mã khôi phục mật khẩu được gửi qua Gmail SMTP. Kiểm tra cả hộp thư rác
   nếu chưa thấy email.
5. Mở `android/` bằng Android Studio. Android Emulator truy cập backend host qua `http://10.0.2.2:8080` trong debug build.

   Có thể build APK debug từ terminal bằng `./gradlew.bat :app:assembleDebug` trong
   `android/` sau khi Android Studio đã nhận Android SDK. APK nằm ở
   `android/app/build/outputs/apk/debug/app-debug.apk`.

## Quy tắc an toàn quan trọng

- Không commit `backend/.env`, token, private key hoặc dữ liệu trong `backend/storage/`.
- Không log request body chứa password, ciphertext, encrypted key envelope hoặc attachment metadata riêng tư.
- Không dùng raw ECDH shared secret trực tiếp làm AES key; luôn dẫn xuất bằng HKDF.
- Không được tái sử dụng cặp AES-GCM key và nonce.
- Password reset khôi phục quyền đăng nhập, không khôi phục E2EE private key hay lịch sử đã mất khoá.

Xem [giao thức mã hóa](docs/protocol.md), [threat-model.md](docs/threat-model.md),
[architecture.md](docs/architecture.md) và [demo-checklist.md](docs/demo-checklist.md)
trước khi sửa mã hóa hoặc quyền nhóm. Với cơ sở dữ liệu đang có lịch sử, xem
[quy trình chuyển đổi dữ liệu](backend/README.md#chuyển-sang-giao-thức-một-khóa-nhóm).
