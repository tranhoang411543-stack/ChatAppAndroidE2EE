# ChatApp backend

Backend TypeScript/NestJS chạy riêng trong thư mục này. Cấu hình local, pnpm lockfile,
PostgreSQL Compose và launcher đều nằm dưới `backend/`; Android app nằm trong `../android/`.

## Yêu cầu

- Node.js 20.19 trở lên
- pnpm 11
- Docker Desktop đang chạy
- Gmail App Password nếu cần gửi OTP email

## Cấu hình lần đầu

Từ thư mục `backend`, sao chép mẫu rồi cập nhật mật khẩu PostgreSQL và Gmail:

```powershell
Copy-Item .env.example .env
```

`backend/.env` bị Git bỏ qua. Không đưa password hoặc mã xác minh vào file khác.

## Chạy backend

Mở PowerShell tại `C:\Project\ChatAppAndroid\backend`:

```powershell
pnpm install
pnpm run start:dev
```

`start:dev` chạy launcher local: kiểm tra cấu hình, khởi động PostgreSQL từ
`infra/docker-compose.yml`, chờ cổng database sẵn sàng, nạp biến `CHATAPP_*` tạm thời,
rồi chạy NestJS ở chế độ watch tại `http://localhost:8080`.

Lệnh hữu ích khác:

```powershell
pnpm run build
pnpm run start:prod
.\run-backend.ps1 -CheckOnly
.\run-backend.ps1 -SkipInfrastructure
```

`start:prod` yêu cầu chạy `pnpm run build` trước. Hai tuỳ chọn launcher dùng khi cần
kiểm tra cấu hình hoặc khi PostgreSQL đã được khởi động riêng.

## Bảo mật local

- Chỉ `argon2` được phép chạy script cài native trong `pnpm-workspace.yaml`.
- PostgreSQL giữ dữ liệu trong Docker volume; không xoá volume để khắc phục lỗi khởi động.
- Attachment ciphertext được lưu trong `storage/`, thư mục này bị Git bỏ qua.
- Không ghi password, OTP, token, ciphertext hoặc nội dung file vào log.
