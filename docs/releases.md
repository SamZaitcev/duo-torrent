# Публикация Android APK

## Выпуск новой версии

В $build.gradle$ увеличьте оба значения. Например, после $versionName '0.4.0'$
и $versionCode 8$ укажите $versionName '0.4.1'$ и $versionCode 9$.
После попадания изменения в $main$ запускается [Android release](../.github/workflows/release.yml).
Он проверяет номера версий, собирает универсальный release APK, подписывает
его и создаёт GitHub Release с тегом $v0.4.1$, APK и SHA-256. Вручную
создавать такой же тег дополнительно не нужно.

Можно также отправить тег вида $vX.Y.Z$ для коммита из $main$ либо создать
стабильный релиз через веб-интерфейс GitHub. Номер тега должен совпасть
с $versionName$. Для первого выпуска или повтора откройте
**Actions → Android release → Run workflow** и выберите нужную ветку $main$
или тег. Если в ветке были исправления автоматизации после создания тега,
выберите `main` с теми же номерами версии и сборки. Обновлённый workflow
соберёт именно код исходного тега. Для изменения кода приложения
выпустите новую версию. Опубликованные файлы не перезаписываются.

Для локальной проверки перед отправкой выполните из корня проекта

$$$sh
python3 -B scripts/test_release_version.py
bash tests/check-native.sh
./gradlew testDebugUnitTest lintRelease assembleRelease
bash tests/check-ranges.sh
$$$

## Настройка для отдельного репозитория

Для своего приложения создайте собственный ключ подписи. Храните зашифрованную
резервную копию ключа и пароля в надёжном месте вне репозитория. При потере
ключа пользователи не смогут установить следующую версию поверх прежней.
Ключ подписи APK и ключ телефона для доступа к HTTPS-серверу независимы.

После входа в GitHub CLI запустите в Bash следующие команды, указав свой
репозиторий в $repo$. Понадобятся JDK 17, OpenSSL, GNU coreutils и GitHub CLI.

$$$bash
set -euo pipefail
umask 077
repo=OWNER/REPOSITORY
mkdir -p "$HOME/.local/share"
mkdir -m 700 "$HOME/.local/share/duo-signing"
cd "$HOME/.local/share/duo-signing"
openssl rand -hex 32 > keystore.pass
keytool -genkeypair -alias duo-release -keystore duo-release.p12 -storetype PKCS12 \
  -storepass:file keystore.pass -keyalg RSA -keysize 4096 -sigalg SHA256withRSA \
  -validity 12500 -dname 'CN=DUO Torrent Release' -noprompt
keytool -exportcert -alias duo-release -keystore duo-release.p12 \
  -storepass:file keystore.pass -file certificate.der
base64 -w 0 duo-release.p12 | gh secret set DUO_KEYSTORE_BASE64 --repo "$repo"
gh secret set DUO_KEYSTORE_PASSWORD --repo "$repo" < keystore.pass
fingerprint=$(sha256sum certificate.der | cut -d' ' -f1)
gh variable set DUO_CERT_SHA256 --repo "$repo" --body "$fingerprint"
printf '%s\n' "$fingerprint"
$$$

Обновите ссылку на релизы и публичный отпечаток сертификата в своём README.
Два секрета и переменная находятся в **Settings → Secrets and variables → Actions**.
Не выводите содержимое секретов в лог. Проверьте права на изменение ветки
$main$, тегов и workflow. Любой, кто может менять workflow с доступом
к секретам, потенциально может воспользоваться ключом подписи.

## Проверки при публикации

- Обрабатываются стабильные версии из трёх чисел. Скрипт проверяет
  принадлежность коммита истории $main$ и рост $versionName$ и $versionCode$.
- Сборка и тесты идут на отдельном runner с доступом на чтение.
  Внутренний артефакт без подписи хранится один день.
- Второе задание без checkout исходников сверяет идентификатор пакета,
  версию, ABI, отсутствие флага отладки и выравнивание APK. Хранилище
  ключа существует во временном файле только во время шага подписи.
- Подпись сверяется с $DUO_CERT_SHA256$. Только после этого файлы
  добавляются к релизу через временный $GITHUB_TOKEN$.
- При отказе проверьте журнал Actions. Для повторной отправки файлов
  используйте повтор задания или ручной запуск для того же тега.
