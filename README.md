# OTG Music Pusher

App Android (Kotlin, Android 7.0+) để đẩy nhạc từ điện thoại sang máy nghe nhạc (DAP) qua cáp OTG.

Giao diện có 3 tab ở menu dưới đáy:

| Tab | Chức năng |
|---|---|
| **Kết nối** | Nhận diện OTG, cấp quyền, nhận diện máy nghe nhạc (Mass Storage / MTP / DAC), xem chi tiết thiết bị, chọn máy nghe nhạc đích và thư mục con |
| **Nhạc** | Thêm nhiều file hoặc cả thư mục, tick chọn từng bài, chọn/bỏ hết, xóa khỏi danh sách |
| **Truyền** | Tóm tắt, thanh tiến trình tổng, tốc độ, thời gian còn lại, trạng thái từng file, nhật ký |

## Build ra APK bằng GitHub

1. Tạo repo mới trên GitHub, upload toàn bộ nội dung thư mục này (nhớ cả thư mục `.github`).
2. Vào tab **Actions**, workflow **Build APK** tự chạy khi push (hoặc bấm **Run workflow**).
3. Chạy xong, mở lần chạy đó, tải file ở mục **Artifacts** (`OtgMusicPusher-apk`) rồi giải nén ra `OtgMusicPusher-debug.apk`.
4. Muốn có bản trong mục **Releases**: tạo tag bắt đầu bằng `v`, ví dụ `v1.0`.

Workflow dùng Gradle 8.9 cài sẵn trên runner nên không cần file `gradlew`. APK là bản debug (đã ký bằng khoá debug), cài trực tiếp được.

## Cách dùng app

1. Cắm máy nghe nhạc vào điện thoại bằng cáp OTG. Trên máy nghe nhạc, chọn chế độ **USB Storage** (hoặc **MTP**), không chọn DAC / chỉ sạc.
2. Tab **Kết nối**: bấm **Cấp quyền**, đồng ý các hộp thoại, rồi bấm **Quét lại** để xem app nhận máy nghe nhạc chưa.
3. Vẫn ở tab **Kết nối**: bấm **Chọn máy nghe nhạc**, chọn ổ USB của máy nghe nhạc rồi bấm "Sử dụng thư mục này". Lựa chọn được nhớ cho lần sau. Điền thư mục con (mặc định `Music`, để trống = thư mục gốc).
4. Tab **Nhạc**: bấm **Thêm file** hoặc **Thêm thư mục**, tick những bài muốn đẩy.
5. Tab **Truyền**: bấm **Bắt đầu đẩy**.

## Lưu ý

- Android không cho app tự ghi thẳng vào ổ USB, nên app dùng bộ chọn thư mục của hệ thống (Storage Access Framework). Cách này chạy được với cả Mass Storage lẫn MTP.
- Android 11 trở lên có thể chặn chọn thư mục gốc của ổ. Nếu gặp thông báo "Không thể dùng thư mục này", hãy chọn hoặc tạo một thư mục con (ví dụ `Music`) trên ổ rồi chọn thư mục đó.
- Thêm cả thư mục thì app giữ nguyên cấu trúc thư mục con ở máy nghe nhạc.
- Giữ app mở và màn hình sáng trong lúc đẩy file (app tự giữ màn hình sáng).
- File trùng tên trên máy nghe nhạc sẽ bị ghi đè.
- Máy nghe nhạc ở chế độ USB DAC thì không copy file được. App sẽ báo chế độ này.
- Danh sách file đang chọn không được lưu khi đóng hẳn app. Máy nghe nhạc đích thì được nhớ.
