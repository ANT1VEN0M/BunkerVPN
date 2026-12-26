# Подпись Android-релизов BunkerVPN

Приватный ключ подписи не хранится в Git. Workflow `.github/workflows/build.yml` получает его из GitHub Actions Secrets.

## Обязательные Secrets

В репозитории откройте **Settings → Secrets and variables → Actions** и добавьте:

- `BUNKER_VPN_KEYSTORE_BASE64` — keystore в Base64. Вставляйте только сам Base64-текст, без кавычек, имени файла и префикса `data:...;base64,`.

### Подготовка Base64 в Termux

```bash
pkg install coreutils
base64 -i bunker-vpn-release.jks | tr -d '\\n'
```

Скопируйте весь вывод и вставьте его в `BUNKER_VPN_KEYSTORE_BASE64`. Не отправляйте его в чат и не публикуйте. Workflow удаляет пробелы и переносы строк перед декодированием, затем проверяет keystore через `keytool`.
- `BUNKER_VPN_STORE_PASSWORD` — пароль хранилища.
- `BUNKER_VPN_KEY_ALIAS` — alias ключа.
- `BUNKER_VPN_KEY_PASSWORD` — пароль ключа.

После настройки запустите **Actions → Build Bunker VPN APK → Run workflow**.

## Важно о смене ключа

Старый ключ ранее находился в публичном репозитории вместе с паролями и считается скомпрометированным. Новый ключ означает новую цепочку подписи: APK, подписанные старым ключом, нельзя обновить поверх новой версии. Для перехода потребуется удалить старое приложение и установить новый APK.

Новый keystore и его пароли нужно хранить в надёжном месте и использовать для каждого следующего релиза. Потеря ключа снова сломает обновления.

## Проверка сертификата в CI

SHA-256 отпечаток сертификата нового релизного ключа (v1.4.16+):

```text
04:BD:B1:90:6A:44:37:73:83:C4:7C:47:9A:83:F5:77:C8:BE:5D:E7:8C:BA:94:DB:43:F2:1A:1F:59:81:37:27
```

Workflow `Build Bunker VPN APK` проверяет подписанные APK через `apksigner verify --print-certs` и останавливает сборку при несовпадении отпечатка. Workflow `Publish BunkerVPN Android Release` повторно проверяет скачанные APK перед публикацией. APK с другим сертификатом публиковать нельзя.

Перед установкой вручную отпечаток можно проверить командой:

```bash
apksigner verify --print-certs BunkerVPN-arm64-v8a.apk
```
