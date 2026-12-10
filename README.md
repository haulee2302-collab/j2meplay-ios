# J2ME Play cho iPhone (Flutter)

Thư mục `appmobie/appios` là mã nguồn iOS chính trong JARPLAY. Bao gồm giao diện Flutter, phiên thuê J2ME, JPC1, Google Sign-In, kho JAR, đồng bộ phiên, giả lập Java local và PiP.

## Runtime giả lập local

`native/java-aot` chứa trình thông dịch bytecode guest viết bằng Java và được RoboVM biên dịch AOT thành framework ARM64. JAR nhập sau khi cài app được đọc và thực thi bởi runtime này. Mỗi phiên có VM và luồng xử lý riêng, giao diện Flutter sử dụng texture CoreVideo qua plugin `jp_aot`. Đây là runtime local duy nhất. Mã nguồn bộ thông dịch Dart và JVM C thử nghiệm đã được loại bỏ.

Runtime đang phát triển: đã kiểm thử AtomicReferenceArray, số học int/long/float/double, mảng nguyên thủy, mảng tham chiếu có kiểu và mảng nhiều chiều (bao gồm kiểm tra kiểu, giới hạn cấp phát), switch, vòng đời MIDlet, Canvas cơ bản, phím/chạm và cách ly hai phiên chạy đồng thời trên JVM máy phát triển. Còn thiếu nhiều opcode, Java/MIDP API, lập lịch guest thread, mạng/proxy, RMS, âm thanh và các thao tác đồ họa đầy đủ. Dữ liệu RMS cũ được giữ trong thư mục người dùng. Tính tương thích với game, build framework iOS và hiệu năng trên iPhone cần kiểm thử riêng. Chạy `bash native/java-aot/check.sh` trên môi trường có JDK 17 để kiểm tra runtime. Fixture `native/java-aot/fixtures/T.java` được giữ lại để mở rộng kiểm thử tương thích Java.

## Build IPA từ Windows

Mỗi lần phát hành IPA có bản sửa mới, tăng số build sau dấu `+` trong `pubspec.yaml` thêm 1. Ví dụ `1.1.9+121` thành `1.1.9+122`.

1. Đẩy nội dung thư mục `appios` lên repo GitHub dành riêng cho iOS (gốc repo chứa `pubspec.yaml` và `.github/workflows/ios.yml`).
2. Chạy workflow Build iOS IPA (chưa ký) trên GitHub Actions. Workflow kiểm thử Java, build framework RoboVM ARM64, tạo khung iOS, phân tích Dart và build trên macOS. IPA chỉ được đóng gói khi framework Java đã được nhúng.
3. Tải artifact `J2MEPlay-unsigned-ipa`. Tên IPA chứa phiên bản và build number lấy từ `pubspec.yaml`; workflow kiểm tra lại hai giá trị trong Info.plist trước khi đóng gói.
4. Ký IPA bằng provisioning profile phù hợp Bundle ID và thiết bị trước khi cài.

Không sao chép cache, thư mục build hoặc file IPA cũ vào mã nguồn iOS. Thư mục `native/java-aot` và `packages` là các thành phần build cần giữ.
