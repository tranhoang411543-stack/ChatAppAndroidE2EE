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

## Chuyển sang giao thức một khóa nhóm

Migration `V25__single_group_content_key.sql` đưa lịch sử mã hóa trước cắt chuyển sang schema `chat_before_single_group_key`. Các khối tệp vẫn nằm trong kho ban đầu. Nhóm đã khởi tạo giữ một `keyId` và giá trị khóa hiện có. Với nhóm đang dở lần đổi khóa, công cụ chuẩn bị chọn khóa gần nhất trong dữ liệu đang phục vụ và đòi một thiết bị thành viên còn mở được khóa đó. Khóa, hồ sơ, hội thoại và thành viên được giữ theo phương án đã duyệt. Android Room 6 làm mới cache tin và bỏ hàng đợi gửi của giao thức trước.

1. **Sao lưu và diễn tập trên bản sao.** Dừng thao tác ghi chat, đặt nonce, thêm/rời nhóm và chuyển thiết bị khi chốt dữ liệu. Sao lưu cả PostgreSQL và kho tệp cùng thời điểm. Nếu nguồn còn ở trước V24, xử lý bước `V24__unified_chat_encryption.sql` trên bản sao trước. V24 có cờ xác nhận riêng `CHATAPP_UNIFIED_CHAT_CUTOVER=confirmed` khi đã có lịch sử.
2. **Chuẩn bị một thiết bị nguồn cho mỗi nhóm đang có khóa.** Trên app trước cắt chuyển, mở nhóm để tải khóa đã chọn vào `ConversationKeyStore`. Chạy lệnh đọc riêng sau trong `backend`, với `CHATAPP_DB_URL` trỏ tới DB V24 đã sao lưu, và chọn các nhóm do thiết bị này chuẩn bị. File đầu vào chứa các `keyId` và bộ khóa công khai của thiết bị nhận.

   ```powershell
   node scripts/group-cutover-input.cjs <source-device-id> <group-id> | Set-Content -Encoding utf8 group-cutover-input.json
   ```

3. **Xuất envelope mới trên thiết bị nguồn.** Dùng APK thử nghiệm và APK instrumentation cùng mã ứng dụng, chữ ký và dữ liệu app đã chứa khóa. Cài bản thử nghiệm đè lên app đang dùng bằng cùng chữ ký để giữ quyền truy cập Keystore, rồi chạy suite `group-key-cutover-export` trước khi mở ghi chat mới. Mỗi nhóm chọn đúng một thiết bị xuất. Ví dụ với bản debug và PowerShell 7, đặt `$serial` thành serial của máy nguồn.

   ```powershell
   Get-Content -Raw group-cutover-input.json |
     adb -s $serial shell -T run-as com.chatapp.android tee files/group-cutover-input.json | Out-Null
   adb -s $serial shell am instrument -w -e suite group-key-cutover-export com.chatapp.android.test/com.chatapp.android.test.GlobalSearchRegressionInstrumentation
   adb -s $serial exec-out run-as com.chatapp.android cat files/group-cutover-output.json |
     Set-Content -Encoding utf8 group-cutover-envelopes.json
   ```

   Nếu chuẩn bị trên nhiều thiết bị, gom các mục JSON của từng output vào một mảng để nhập. Output chỉ chứa mã định danh và envelope đã ký. App mới sử dụng cùng giá trị khóa để mở gói theo định dạng mới.
4. **Khởi động backend mới trong môi trường cắt chuyển.** Sau khi đối chiếu bản sao lưu, đặt các biến sau trong tiến trình dùng để khởi động backend. V25 kiểm tra chữ ký nguồn, quyền sở hữu envelope cũ của nguồn, danh sách thiết bị đích và fingerprint. Bước cắt chuyển dừng nếu thiếu hoặc thừa envelope, hoặc sổ nonce không khớp.

   ```powershell
   $env:CHATAPP_SINGLE_GROUP_KEY_CUTOVER = 'confirmed'
   $env:CHATAPP_GROUP_CUTOVER_ENVELOPES = (Resolve-Path group-cutover-envelopes.json).Path
   ```

   Với DB trống, migration tự chạy. Với DB có tin nhưng chưa có khóa nhóm, dùng cờ xác nhận sau khi sao lưu và có thể bỏ qua file envelope. Khi migration đã hoàn tất, gỡ các biến chuẩn bị.
5. **Kiểm tra trước khi mở ghi.** Đối chiếu kho lưu trữ, khóa được giữ và tổng nonce đã phát. Thử gửi chữ, ảnh/tệp, thêm người, rời nhóm và đổi thiết bị giữa các bản Android mới. Phục hồi snapshot dùng cùng khóa chỉ an toàn khi giữ đầy đủ sổ nonce trước và sau snapshot. Giữ nhóm ở chế độ đọc khi sổ nonce cần đối chiếu.

[Giao thức mã hóa hiện hành](../docs/protocol.md) · [Kế hoạch và tiêu chí nghiệm thu](../docs/ke-hoach-mot-khoa-noi-dung-cho-nhom.md)

### Kiểm thử PostgreSQL riêng

Từ thư mục `backend`, trỏ `CHATAPP_SEED_TEST_DATABASE_URL` đến một DB PostgreSQL thử nghiệm trống trên loopback, cổng khác 5434, tên dạng `chatapp_seed_test_<16 ký tự hex>`. Kiểm thử tạo và dọn schema thử nghiệm trong DB đó. Ca kiểm thử cắt chuyển sử dụng schema archive thật và dừng nếu tên schema này đã tồn tại.

```powershell
node --test --test-concurrency=1 scripts/unified-chat.test.cjs scripts/group-membership.test.cjs scripts/group-limit.test.cjs scripts/device-switch-qr.test.cjs scripts/search-people.test.cjs scripts/seed-john-e2ee-demo.test.cjs
```

## Thông báo tin nhắn Android

- Tạo Android app Firebase có package `com.chatapp.android` và đặt `google-services.json`
  vào `android/app/`. Gradle chỉ bật Google Services plugin khi file cấu hình này tồn tại.
- Cấp cho backend một Firebase service account có quyền gửi Firebase Cloud Messaging, sau đó
  đặt `CHATAPP_FCM_PROJECT_ID`, `CHATAPP_FCM_CLIENT_EMAIL` và `CHATAPP_FCM_PRIVATE_KEY`
  trong `backend/.env`. Không commit hoặc gửi private key qua chat.
- Migration `V16__push_notification_outbox.sql` lưu hàng đợi gửi push cùng giao dịch lưu tin.
  FCM chỉ nhận mã hội thoại/tin nhắn và tiêu đề; Android tải ciphertext qua API rồi giải mã
  trên thiết bị để hiện nội dung xem trước.
- Android 13 trở lên yêu cầu người dùng cho phép thông báo. Cài app mới sẽ hiện hộp thoại quyền
  sau khi đăng nhập.

## Bảo mật local

- Chỉ `argon2` được phép chạy script cài native trong `pnpm-workspace.yaml`.
- PostgreSQL giữ dữ liệu trong Docker volume; không xoá volume để khắc phục lỗi khởi động.
- Bản mã tệp đính kèm mặc định được lưu trong `storage/unified-attachments/`, thư mục này bị Git bỏ qua.
- Không ghi password, OTP, token, ciphertext hoặc nội dung file vào log.

## Tạo dữ liệu chat mẫu local

Khởi động backend và PostgreSQL local, sau đó kết nối một thiết bị Android đã đăng nhập
bằng tài khoản cần nhận dữ liệu. Cài hoặc cập nhật bản debug mới nhất của project lên thiết bị
trước khi chạy script; bản app cần cùng khóa ký debug với bản test trên máy tính và truy cập
được backend local. Với điện thoại dùng
URL backend `http://127.0.0.1:8080/`, có thể thiết lập đường kết nối bằng:

```powershell
adb -s <serial-thiet-bi> reverse tcp:8080 tcp:8080
```

Chạy từ thư mục `backend` và nhập email tài khoản khi script hỏi:

```powershell
node scripts\seed-john-e2ee-demo.cjs
```

Nếu có nhiều thiết bị, script yêu cầu chọn serial; có thể đặt `ANDROID_SERIAL` trước
khi chạy. Script build và cài APK kiểm thử debug để sử dụng phiên đăng nhập và khóa trên
chính thiết bị, rồi kiểm tra email và khóa trước khi tạo tài khoản mẫu. Token và khóa
riêng của tài khoản được chọn không được xuất khỏi thiết bị.

Script tạo 27 tài khoản thử nghiệm với họ tên, ngày sinh, giới tính, giới thiệu và ảnh đại diện;
không thêm số điện thoại. Trong đó có 15 bạn bè, 5 lời mời gửi đến, 2 lời mời do tài khoản
được chọn gửi đi và 5 tài khoản chưa có quan hệ bạn bè. Bộ ảnh có 20 ảnh minh họa, 7 ảnh
được dùng lại.

Script tạo 15 đoạn chat riêng và 3 nhóm, mỗi nhóm có 10 người. Nhóm được tạo trước với các
thành viên mẫu và có tin nhắn ban đầu; sau đó một thành viên trong nhóm thêm tài khoản được
chọn qua API thêm thành viên và bọc khóa lịch sử cho thiết bị của tài khoản đó. Mỗi cuộc
trò chuyện có 56 tin, chia đều 28 tin của tài khoản được chọn và 28 tin của các thành viên
khác. Cả hai phía đều có tin ngắn, tin dài, ảnh và tệp. Lời mời đang chờ và tài khoản chưa
kết bạn không có chat riêng với tài khoản được chọn. Tin mẫu được gửi qua API hiện tại và
có thể tạo thông báo trên thiết bị.

Tài khoản thử nghiệm dùng email `@chatapp.test` và được tạo local, không gửi OTP email.
Khóa của các tài khoản thử nghiệm được mã hóa bằng Windows DPAPI và nằm trong
`backend/storage/` đã bị Git bỏ qua. Mỗi tài khoản đích có bộ dữ liệu riêng; khi chạy
lại cho cùng tài khoản, script tiếp tục dữ liệu mẫu của phiên bản này và dừng nếu phát
hiện cuộc trò chuyện đã có tin ngoài kế hoạch. Dữ liệu từ phiên bản cũ được giữ nguyên;
lần đầu chạy phiên bản này cho cùng email sẽ tạo thêm một bộ dữ liệu mẫu mới, không đổi
tên hoặc xóa các tài khoản và cuộc trò chuyện cũ.

Để bổ sung avatar cho các tài khoản mẫu đã được tạo trước đó, chạy lệnh dưới đây và
nhập cùng email. Chế độ này kiểm tra cả bộ mẫu hiện tại và các bộ mẫu phiên bản cũ trên
máy; không cần kết nối Android, không tạo thêm tài khoản hoặc tin nhắn và không ghi đè
avatar đã có. Backend và PostgreSQL local vẫn cần đang chạy:

```powershell
node scripts\seed-john-e2ee-demo.cjs avatars
```

Để kiểm tra lại bộ dữ liệu mới mà không tạo thêm tin, chạy lệnh sau và nhập cùng email:

```powershell
node scripts\seed-john-e2ee-demo.cjs audit
```

## Chính sách một thiết bị

Migration `V10__single_device_switch_policy.sql` cố ý xóa toàn bộ hàng tài khoản và
dữ liệu phụ thuộc trong PostgreSQL trước khi bật lại ràng buộc một thiết bị hoạt động
cho mỗi tài khoản. Khi backend chạy migration này, tài khoản, phiên đăng nhập, MFA,
hội thoại, tin nhắn và phong bì khóa đã lưu trong cơ sở dữ liệu sẽ bị xóa. Ở lần khởi động
đầu tiên sau migration, backend cũng xóa các tệp đính kèm đã mã hóa trong
`CHATAPP_STORAGE_ROOT/attachments`. Việc này không thể khôi phục. Chỉ dùng migration này
cho lần reset demo mà chủ dự án đã yêu cầu. Backend giữ lại hash một chiều của token phiên cũ
để các cài đặt ứng dụng đang kết nối nhận biết lần reset và xóa khóa/cache cục bộ khi kết nối
lại; các hash này không thể dùng để đăng nhập.

## Chuyển đổi thiết bị bằng mã QR

Backend áp dụng migration `V22__device_switch_qr_authorization.sql` khi khởi động.
Hai thiết bị cần chạy phiên bản ứng dụng mới: luồng cũ chỉ xác nhận bằng mật khẩu
không còn đủ điều kiện hoàn tất chuyển đổi.

Trên thiết bị đang đăng nhập, mở **Chuyển đổi thiết bị** và xác nhận bằng TOTP;
nếu tài khoản chưa bật TOTP, ứng dụng gửi mã OTP tới email của tài khoản. Sau khi
xác nhận, mã QR được tạo ngay, kể cả khi thiết bị mới chưa đăng nhập. Đăng nhập
trên thiết bị mới, quét mã và giữ cả hai thiết bị kết nối cho tới khi chuyển đổi
hoàn tất. Mã có thời hạn 10 phút tính từ lúc bắt đầu xác nhận; nếu hết hạn hoặc
hủy giữa chừng, bắt đầu lại trên thiết bị đang đăng nhập.

Sau khi thiết bị mới quét QR, thiết bị cũ gửi khóa riêng cấp tài khoản đã mã hóa cho thiết bị đích. Thiết bị mới chứng minh đã nhập khóa đó để có thể dẫn xuất lại khóa chat riêng. Với chat nhóm, thiết bị cũ bọc từng khóa nhóm cho máy mới, rồi máy mới mở và xác nhận từng khóa.
Không chia sẻ hoặc lưu ảnh mã QR. Chức năng OTP email cần cấu hình gửi email đang
hoạt động của backend.

## Gọi thoại và gọi video trong chat riêng

Chạy `pnpm run start:dev` từ thư mục `backend` để áp dụng các migration cuộc gọi khi khởi động. V29 và V30 lưu kết quả và thời lượng cuộc gọi trong lịch sử chat riêng. Thời lượng bắt đầu khi ứng dụng báo WebRTC đã kết nối. Lịch sử dùng metadata của cuộc gọi, còn tín hiệu thiết lập được xoá khi cuộc gọi kết thúc.

Hai thiết bị dùng APK có WebRTC. Khi máy nhận ở nền, backend gửi lời mời qua FCM nếu Android đã đăng ký token và cho phép thông báo. Máy nhận lấy và xác thực lời mời qua API rồi hiện thông báo có nút nghe và từ chối. Push cuộc gọi dùng thời gian chờ nghe còn lại của bản ghi (tối đa 45 giây). Có thể thử kết nối trực tiếp khi hai máy dùng mạng cho phép kết nối ngang hàng.

Khi hai máy ở các mạng khác nhau, có thể cấu hình STUN và TURN trong `.env`. TURN chuyển tiếp luồng WebRTC khi đường kết nối trực tiếp bị NAT hoặc tường lửa chặn. [WebRTC ICE](https://webrtc.org/getting-started/peer-connections)

| Biến môi trường | Giá trị |
| --- | --- |
| `CHATAPP_CALL_STUN_URLS` | Các URL STUN, cách nhau bằng dấu phẩy |
| `CHATAPP_CALL_TURN_URLS` | Các URL TURN, cách nhau bằng dấu phẩy |
| `CHATAPP_CALL_TURN_SECRET` | Cùng giá trị bí mật `static-auth-secret` của Coturn với `use-auth-secret` |

Giữ TURN secret trên backend và Coturn. Android nhận thông tin xác thực TURN có thời hạn sau khi đăng nhập. Ngoài môi trường debug cục bộ, dùng HTTPS cho REST và WSS cho realtime. [Cấu hình Coturn](https://github.com/coturn/coturn/blob/master/examples/etc/turnserver.conf)

Hai đầu Android xác thực SDP, dấu vân tay chứng chỉ DTLS và các ICE candidate bằng AES-GCM. Mỗi hướng báo hiệu dùng một khóa HKDF-SHA-256 dẫn xuất từ khóa chat riêng đã xác minh và ngữ cảnh cuộc gọi. WebRTC dùng DTLS-SRTP cho media. Backend giữ trạng thái gọi và bản mã báo hiệu trong thời gian ngắn để giao lời mời, xử lý mất kết nối và hết hạn. [WebRTC Security Architecture](https://www.rfc-editor.org/rfc/rfc8827.html)

## Đổi mật khẩu khi đã đăng nhập

Backend áp dụng migration `V23__password_change_otp.sql` khi khởi động. Người dùng
xác nhận bằng TOTP nếu đã bật ứng dụng xác thực; nếu chưa bật, backend gửi OTP tới
email tài khoản và cần có cấu hình gửi email hoạt động. Sau khi xác nhận, người dùng
nhập mật khẩu mới và xác nhận mật khẩu trên ứng dụng. Yêu cầu đổi mật khẩu có
thời hạn 10 phút, gắn với phiên và thiết bị đã yêu cầu, và chỉ dùng được một lần;
mã TOTP vẫn thay đổi theo ứng dụng xác thực.

Sau khi đổi mật khẩu, các phiên cũ bị thu hồi và ứng dụng đang sử dụng nhận phiên
mới. API không còn chấp nhận đổi mật khẩu chỉ bằng mật khẩu cũ; các bản ứng dụng
cũ cần được cập nhật để tiếp tục dùng chức năng này.
