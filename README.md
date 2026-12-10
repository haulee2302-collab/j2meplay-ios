# J2ME Play cho iPhone (Flutter)

Thư mục `appmobie/appios` là mã nguồn iOS chính trong JARPLAY. Đồng bộ từ repo `haulee2302-collab/j2meplay-ios`, commit `483e420`. Bao gồm giao diện Flutter, phiên thuê J2ME, JPC1, Google Sign-In, Kho JAR, đồng bộ phiên, giả lập Java local thử nghiệm, JVM C và plugin PiP.

## Build IPA từ Windows

Mỗi lần phát hành IPA có bản sửa mới, tăng số build sau dấu `+` trong `pubspec.yaml` thêm 1. Ví dụ `1.1.9+121` thành `1.1.9+122`.

1. Đẩy nội dung thư mục `appios` lên repo GitHub dành riêng cho iOS (gốc repo chứa `pubspec.yaml` và `.github/workflows/ios.yml`).
2. Chạy workflow Build iOS IPA (chưa ký) trên GitHub Actions. Workflow tạo khung iOS, sao chép lõi C, phân tích Dart và build trên macOS.
3. Tải artifact `J2MEPlay-unsigned-ipa`. Tên IPA chứa phiên bản và build number lấy từ `pubspec.yaml`; workflow kiểm tra lại hai giá trị trong Info.plist trước khi đóng gói.
4. Ký IPA bằng provisioning profile phù hợp Bundle ID và thiết bị trước khi cài.

Không sao chép cache, thư mục build hoặc file IPA cũ vào mã nguồn iOS. Thư mục `native/jvmcore` và `packages` là thành phần build cần giữ; `vmtest` là kiểm thử JVM.
