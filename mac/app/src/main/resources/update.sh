# Puts a new Tunely.app in the place of the old one, once Tunely has ended, and opens it.
# Updates.kt starts it: pid, the old app, the new app, and the file that tells what went wrong.
pid=$1 app=$2 new=$3 failed=$4
old="${app%.app}-old.app"

# Closing the connections takes a moment.
for _ in $(seq 300); do
    kill -0 "$pid" 2> /dev/null || break
    sleep 0.2
done
if kill -0 "$pid" 2> /dev/null; then
    rm -rf "$new"
    echo "Tunely did not end. Quit it and try again." > "$failed"
    exit 1
fi

rm -rf "$old"
if ! said=$(mv "$app" "$old" 2>&1); then
    echo "macOS did not let Tunely replace itself. Allow it in System Settings > Privacy & Security > App Management. ($said)" > "$failed"
    rm -rf "$new"
elif ! said=$(mv "$new" "$app" 2>&1); then
    echo "The new version could not be put in place. ($said)" > "$failed"
    mv "$old" "$app"
else
    rm -rf "$old"
fi
open "$app"
