# Stop on a Java older than Loop needs (r1-02, #233). The version comes from the release file of the Java picked
# above, so no JVM starts for the check. A java with no release file beside it, such as the macOS /usr/bin/java
# stub, starts as before and fails on its own if it is too old.
if [ "$JAVACMD" = "$APP_HOME/runtime/bin/java" ] ; then
    loop_java_source=runtime
    loop_java_path=$JAVACMD
elif [ -n "$LOOP_JAVA_HOME" ] && [ "$JAVACMD" = "$LOOP_JAVA_HOME/bin/java" ] ; then
    loop_java_source=LOOP_JAVA_HOME
    loop_java_path=$JAVACMD
elif [ -n "$JAVA_HOME" ] ; then
    loop_java_source=JAVA_HOME
    loop_java_path=$JAVACMD
else
    loop_java_source=PATH
    loop_java_path=$( command -v java )
fi
# Follow symlinks (a java on the PATH is often one) to the java inside its home, at most 40 links deep. With no
# readlink on the PATH, the target comes from `ls -ld`, as the lookup of APP_HOME above reads it.
loop_java_bin=$loop_java_path
loop_java_links=0
while [ -h "$loop_java_bin" ] && [ "$loop_java_links" -lt 40 ] ; do
    if command -v readlink > /dev/null 2>&1 ; then
        loop_java_link=$( readlink "$loop_java_bin" )
    else
        loop_java_link=$( ls -ld "$loop_java_bin" )
        loop_java_link=${loop_java_link#*' -> '}
    fi
    case $loop_java_link in
      /*) loop_java_bin=$loop_java_link ;;
      *)  loop_java_bin=${loop_java_bin%/*}/$loop_java_link ;;
    esac
    loop_java_links=$(( loop_java_links + 1 ))
done
loop_java_release=${loop_java_bin%/*}/../release
if [ -r "$loop_java_release" ] ; then
    loop_java_version=$( sed -n 's/^JAVA_VERSION="\(.*\)"$/\1/p' "$loop_java_release" )
    # The feature release: 21 for 21.0.10, 25 for 25-ea, 8 for 1.8.0_402.
    loop_java_major=${loop_java_version%%[!0-9]*}
    if [ "$loop_java_major" = 1 ] ; then
        loop_java_major=${loop_java_version#1.}
        loop_java_major=${loop_java_major%%[!0-9]*}
    fi
    if [ -n "$loop_java_major" ] && [ "$loop_java_major" -lt 21 ] ; then
        die "Loop needs Java 21 or later, found $loop_java_version at $loop_java_path (from $loop_java_source)"
    fi
fi
