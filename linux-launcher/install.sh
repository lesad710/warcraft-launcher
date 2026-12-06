#!/bin/sh
set -e
DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
mkdir -p "$HOME/.local/bin" "$HOME/.local/share/applications" "$HOME/.local/share/icons"
cat > "$HOME/.local/bin/blizz4a-launcher" <<INNER
#!/bin/sh
exec python3 "$DIR/launcher.py" "\$@"
INNER
chmod +x "$HOME/.local/bin/blizz4a-launcher"
sed "s|@DIR@|$DIR|g" "$DIR/blizz4a-launcher.desktop" > "$HOME/.local/share/applications/blizz4a-launcher.desktop"
cp "$DIR/icon.svg" "$HOME/.local/share/icons/blizz4a-launcher.svg"
echo "Установлено. Запуск: blizz4a-launcher (или из меню приложений)"
