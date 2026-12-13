#!/system/bin/sh
# 在设备上跑：sh check-host-kernel.sh
# 读 /proc/config.gz，报告宿主内核引擎需要的项是否具备。
CFG=/proc/config.gz
if [ ! -r "$CFG" ]; then
  echo "宿主内核没开 CONFIG_IKCONFIG_PROC，读不到配置；常见于厂商内核"
  echo "退而求其次：ls /proc/self/ns 看 namespace，cat /proc/cgroups 看 cgroup"
  ls /proc/self/ns 2>/dev/null
  exit 1
fi
LIST="CONFIG_NAMESPACES CONFIG_USER_NS CONFIG_PID_NS CONFIG_NET_NS CONFIG_UTS_NS CONFIG_IPC_NS \
CONFIG_CGROUPS CONFIG_CGROUP_DEVICE CONFIG_CGROUP_FREEZER CONFIG_MEMCG CONFIG_SECCOMP \
CONFIG_SECCOMP_FILTER CONFIG_ANDROID_BINDERFS CONFIG_OVERLAY_FS CONFIG_FUSE_FS CONFIG_TMPFS_XATTR"
MISS=0
for k in $LIST; do
  if zcat "$CFG" | grep -q "^$k=y"; then
    echo "ok   $k"
  else
    echo "MISS $k"
    MISS=$((MISS+1))
  fi
done
echo "缺失 $MISS 项；缺 USER_NS 时宿主内核引擎只能跑单实例。"
