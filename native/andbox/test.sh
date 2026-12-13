#!/bin/sh
# andbox 自检：单线程、多线程、fork+exec 三条路径都要真正落进盒子。
set -e
cd "$(dirname "$0")/../.."
root=$(mktemp -d)
trap 'rm -rf "$root"' EXIT
gcc -O2 -o /tmp/andbox-test-run native/andbox/box.c
mkdir -p "$root/system/bin"
touch "$root/system/bin/marker"

cat > /tmp/andbox-hi.c <<'C'
#include <stdio.h>
int main(void){ puts("HELLO-FROM-GUEST"); return 0; }
C
gcc -static -O2 -o "$root/system/bin/hello" /tmp/andbox-hi.c
[ "$(/tmp/andbox-test-run "$root" /system/bin/hello)" = "HELLO-FROM-GUEST" ] || { echo "失败：单进程"; exit 1; }

cat > /tmp/andbox-th.c <<'C'
#include <pthread.h>
#include <stdio.h>
#include <fcntl.h>
#include <unistd.h>
static void *th(void *a){ (void)a; int fd=open("/system/bin/marker",O_RDONLY); printf("THREAD-OPEN=%d\n",fd>=0); if(fd>=0) close(fd); return 0; }
int main(void){ int fd=open("/system/bin/marker",O_RDONLY); printf("MAIN-OPEN=%d\n",fd>=0); if(fd>=0) close(fd);
  pthread_t t; pthread_create(&t,0,th,0); pthread_join(t,0); return 0; }
C
gcc -static -O2 -pthread -o "$root/system/bin/threads" /tmp/andbox-th.c
out=$(/tmp/andbox-test-run "$root" /system/bin/threads)
echo "$out" | grep -q "THREAD-OPEN=1" || { echo "失败：线程未改写"; exit 1; }

cat > /tmp/andbox-pc.c <<'C'
#include <stdio.h>
#include <unistd.h>
#include <sys/wait.h>
int main(void){ pid_t p=fork(); if(p==0){ char *a[]={"/system/bin/child",0}; execv(a[0],a); _exit(9);} int st; waitpid(p,&st,0); printf("CHILD-EXIT=%d\n", WIFEXITED(st)?WEXITSTATUS(st):-1); return 0; }
C
cat > /tmp/andbox-ch.c <<'C'
#include <stdio.h>
int main(void){ puts("CHILD-RAN"); return 7; }
C
gcc -static -O2 -o "$root/system/bin/parent" /tmp/andbox-pc.c
gcc -static -O2 -o "$root/system/bin/child" /tmp/andbox-ch.c
out=$(/tmp/andbox-test-run "$root" /system/bin/parent)
echo "$out" | grep -q "CHILD-RAN" || { echo "失败：fork+exec 未改写"; exit 1; }
echo "$out" | grep -q "CHILD-EXIT=7" || { echo "失败：子进程退出码未透传"; exit 1; }

echo "andbox 自检 OK：单进程 / 线程 / fork+exec"
