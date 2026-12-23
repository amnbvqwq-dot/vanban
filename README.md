# Máy Tính Pro (com.htmlstudio.maytinh)

Dự án này được đóng gói tự động bởi **HTML to APK Studio**.

## Cách tạo file .APK thật nhanh nhất (Không cần Android Studio)
1. Tải toàn bộ thư mục này lên một Repository trên **GitHub**.
2. Vào mục **Actions** -> Chọn workflow **Build Android APK**.
3. Đợi khoảng 2 phút và tải file **app-debug.apk** trong phần **Artifacts**.

## Hoặc Build trực tiếp trên máy tính (yêu cầu Node.js & Android SDK)
```bash
npm install
npx cap add android
npx cap sync android
cd android && ./gradlew assembleDebug
```
