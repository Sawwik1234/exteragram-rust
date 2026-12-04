# exteraGram Rust

Первый экран независимого Android-клиента — локальный черновик «Избранного». Введите текст и нажмите «Сохранить на устройстве». При следующем запуске приложение прочитает сохранённый текст. Чтобы очистить черновик, сохраните пустое поле.

Rust хранит текст в закрытом каталоге приложения и заменяет файл через временную копию. Android Activity отвечает за ввод и вызывает Rust через JNI. Эта версия работает без сети. Вход в Telegram, синхронизация и загрузка плагинов exteraGram пока не реализованы.

## Сборка

Нужны JDK 17, Gradle 8.9, Android SDK Platform 35, Build Tools 35.0.0, NDK 27.2.12479018 и стабильный Rust. Укажите ANDROID_HOME и ANDROID_NDK_HOME. Из корня проекта выполните:

```sh
rustup target add aarch64-linux-android x86_64-linux-android
cargo install cargo-ndk --version 3.5.4 --locked
cargo test --locked
cargo ndk -p 24 -t arm64-v8a -t x86_64 -o app/src/main/jniLibs build --locked --release
gradle assembleDebug
```

APK появится в `app/build/outputs/apk/debug/app-debug.apk`. Установка на Android 7.0 или новее: `adb install -r app/build/outputs/apk/debug/app-debug.apk`. Поддерживаются устройства arm64 и эмуляторы x86_64.
