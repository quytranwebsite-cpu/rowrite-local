# RoWrite Local (Android)

Ứng dụng Android độc lập (100% offline, không đăng nhập, không server hãng) dành cho bảng viết thông minh **Royole RoWrite (RY0201)**.

## Giao thức BLE đã tích hợp
- **Service UUID**: `6E400001-B5A3-F393-E0A9-E50E24DCCA9E`
- **Write Command**: `6E400002-B5A3-F393-E0A9-E50E24DCCA9E`
- **Real-time Pen Data Notify**: `6E400003-B5A3-F393-E0A9-E50E24DCCA9E` (gói 10 byte Big-Endian: `x: uint16`, `y: uint16`, `pressure: uint16`, `time: uint32`)
- **Event Notify**: `6E400004-B5A3-F393-E0A9-E50E24DCCA9E`
- **Small / Big Data Notify**: `6E400005-...` / `6E400006-...`

## Cách build thành file `.apk` để cài lên điện thoại

### Cách 1: Build bằng Android Studio (trên máy Windows)
1. Cài **Android Studio** (có sẵn JDK 17 + Android SDK Platform 35).
2. Chọn **Open** -> trỏ tới thư mục `z:\RoWriteAndroid`.
3. Chờ Gradle sync xong, cắm điện thoại Android (bật USB Debugging) -> bấm **Run** (hoặc **Build > Build Bundle(s) / APK(s) > Build APK(s)**).

### Cách 2: Không cần cài Android Studio (Build tự động qua GitHub Actions)
1. Tạo 1 repository mới trên GitHub và push toàn bộ thư mục `z:\RoWriteAndroid` lên nhánh `main`:
   ```powershell
   cd z:\RoWriteAndroid
   git init
   git add .
   git commit -m "Initial RoWrite Local Android app"
   git branch -M main
   git remote add origin <URL_REPO_CUA_BAN>
   git push -u origin main
   ```
2. Vào tab **Actions** trên GitHub -> chọn workflow **Build Android APK** -> tải về artifact `RoWriteLocal-debug-apk` (`app-debug.apk`) và cài vào điện thoại.

## Lưu ý khi kết nối lần đầu
- Bật Bluetooth (và Vị trí nếu máy chạy Android 11 trở xuống).
- Nếu bảng RoWrite từng khóa ghép nối với tài khoản cũ, có thể chọc lỗ reset trên bảng (nếu có) hoặc vào mục **BLE Log** (biểu tượng `>_` góc trên) để xem phản hồi thực tế từ firmware.
