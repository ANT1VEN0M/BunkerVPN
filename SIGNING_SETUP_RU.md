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
