# J2ME Play cho iPhone (Flutter)

Thư mục `appmobie/appios` là mã nguồn iOS chính trong JARPLAY. Bao gồm giao diện Flutter, phiên thuê J2ME, JPC1, Google Sign-In, kho JAR, đồng bộ phiên, giả lập Java local và PiP.

## Runtime giả lập local

JVM Dart trong lib/jvm là lõi giả lập local duy nhất, khôi phục từ build 119. Mỗi phiên có VM, scheduler, mạng và RMS riêng. Khi chạy ẩn, game tiếp tục xử lý logic nhưng không xuất khung hình Flutter nếu không có PiP. iOS vẫn có thể tạm ngưng ứng dụng ở nền.

## Build IPA từ Windows

Mỗi lần phát hành IPA có bản sửa mới, tăng số build sau dấu `+` trong `pubspec.yaml` thêm 1. Ví dụ `1.1.9+121` thành `1.1.9+122`.

1. Đẩy nội dung thư mục `appios` lên repo GitHub dành riêng cho iOS (gốc repo chứa `pubspec.yaml` và `.github/workflows/ios.yml`).
2. Chạy workflow Build iOS IPA (chưa ký) trên GitHub Actions. Workflow tạo khung iOS, phân tích Dart và build trên macOS.
3. Tải artifact `J2MEPlay-unsigned-ipa`. Tên IPA chứa phiên bản và build number lấy từ `pubspec.yaml`; workflow kiểm tra lại hai giá trị trong Info.plist trước khi đóng gói.
4. Ký IPA bằng provisioning profile phù hợp Bundle ID và thiết bị trước khi cài.

Không sao chép cache hoặc thư mục build. Thư mục packages chứa các plugin hiển thị phiên thuê và PiP cần giữ.
