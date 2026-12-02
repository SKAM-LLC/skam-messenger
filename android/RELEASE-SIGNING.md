# Подписанная Android-версия

Production APK/AAB использует отдельный release-ключ, предоставленный владельцем. Ключи автоматически не создаются. Debug-сборка остаётся доступной без production credentials.

## Обязательные параметры

| Переменная окружения | Значение |
| --- | --- |
| `SKAM_RELEASE_STORE_FILE` | Абсолютный путь к существующему JKS/PKCS12 **вне репозитория** |
| `SKAM_RELEASE_STORE_PASSWORD` | Пароль хранилища |
| `SKAM_RELEASE_KEY_ALIAS` | Alias private key внутри хранилища |
| `SKAM_RELEASE_KEY_PASSWORD` | Пароль private key |

Пароли не записываются в Gradle properties, исходники, команды сборки или аргументы JVM. Сборка читает только окружение своего процесса. Хранилища `.jks/.keystore/.p12/.pfx` и `keystore.properties` также исключены из Git.

`npm run build:release` проверяет наличие этих параметров, доступность внешнего файла и отсутствие стандартного debug-ключа **до** изменения метки сборки или web assets. Gradle дополнительно открывает реальное хранилище, проверяет private key/сертификат/срок действия и отвергает сертификат `Android Debug`, даже если его файл или alias переименованы. APK/AAB release не откатывается к unsigned или debug подписи при ошибке.

## Пример PowerShell

Используйте уже предоставленное владельцем хранилище. Пример запрашивает пароли без отображения и не включает их в историю команд:

```powershell
$env:SKAM_RELEASE_STORE_FILE = 'D:\Private\skam-release.jks'
$env:SKAM_RELEASE_KEY_ALIAS = Read-Host 'Release key alias'
$skamStoreSecret = Read-Host 'Keystore password' -AsSecureString
$skamKeySecret = Read-Host 'Key password' -AsSecureString
$env:SKAM_RELEASE_STORE_PASSWORD = [System.Net.NetworkCredential]::new('', $skamStoreSecret).Password
$env:SKAM_RELEASE_KEY_PASSWORD = [System.Net.NetworkCredential]::new('', $skamKeySecret).Password

try {
    npm run build:release
    if ($LASTEXITCODE -ne 0) { throw 'Web release preparation failed' }
    Push-Location android
    try {
        .\gradlew.bat :app:assembleRelease :app:bundleRelease --no-daemon --no-configuration-cache
        if ($LASTEXITCODE -ne 0) { throw 'Signed Android build failed' }
    } finally { Pop-Location }
} finally {
    Remove-Item Env:SKAM_RELEASE_STORE_PASSWORD -ErrorAction SilentlyContinue
    Remove-Item Env:SKAM_RELEASE_KEY_PASSWORD -ErrorAction SilentlyContinue
    $skamStoreSecret.Dispose()
    $skamKeySecret.Dispose()
}
```

На Linux/macOS передайте те же переменные через секреты CI или защищённый интерактивный ввод и используйте `./gradlew`. Для подписанной сборки отключайте configuration cache и daemon, как в примере. Не публикуйте дампы окружения и signing configuration.

## Проверка результата

- APK: `android/app/build/outputs/apk/release/app-release.apk`.
- AAB: `android/app/build/outputs/bundle/release/app-release.aab`.
- Проверьте APK через Android SDK `apksigner verify --verbose --print-certs` и сравните SHA-256 сертификата с release-сертификатом владельца. Проверка AAB: `jarsigner -verify -strict -certs`.
- Выполните установку/обновление и сценарии телефона: вход, микрофон, запись/проигрывание голоса, фото в обе стороны, background/reconnect. Подпись не заменяет функциональные испытания.
- Для последующих обновлений требуется совместимая подпись и увеличенный `versionCode`. Текущий тестовый APK с debug-подписью нельзя обновить обычной установкой APK с другим ключом. Переход тестовых аккаунтов на release требует отдельной процедуры сохранения/восстановления доступа; инструмент ничего не удаляет с телефона.

## Проверки без production-ключа

```text
node scripts/test-release-signing.mjs
gradlew :app:validateSkamReleaseSigning --no-daemon --no-configuration-cache
```

Первая команда проверяет environment gate и ранний отказ без изменения build inputs; она не генерирует ключи. Вторая при отсутствующих параметрах **должна завершиться ошибкой**, перечисляющей только имена отсутствующих переменных. Реальная подпись APK/AAB проверяется только после предоставления хранилища владельцем.
