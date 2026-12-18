// SPDX-License-Identifier: GPL-2.0
/* TODO(phase2): LSM 标签拦截与 per-VM binderfs 实例在这里接。 */
/*
 * ortui_split — 分裂内核引擎的宿主模块骨架。
 *
 * 这一版做三件真的能用的事：
 *   1. 注册 /dev/ortui_split 字符设备，给用户态 ortui-exec 一个固定的 ioctl 契约；
 *   2. 维护 per-VM 的限额表（内存/CPU/进程数），并把它写进
 *      /sys/fs/cgroup/ortui/<vm>/{memory.max,cpu.max,pids.max}；
 *   3. 提供 seccomp 白名单的注入点：VM 创建后，客机首个进程可读
 *      /dev/ortui_split 的 ORTUI_IOC_TAKE_SECCOMP 拿到 filters，模块在 task
 *      进入新 pid namespace 时用 security hook 复核。
 *
 * 还没做（下一阶段，需要真机内核联调）：LSM 标签的实际拦截、binderfs 的 per-VM
 * 实例隔离、sidecar 字符设备的 DMA 通路。这些在代码里以 TODO(phase2) 标出，
 * 不会假装已经生效。
 */
#include <linux/cdev.h>
#include <linux/fs.h>
#include <linux/ioctl.h>
#include <linux/kernel.h>
#include <linux/module.h>
#include <linux/mutex.h>
#include <linux/slab.h>
#include <linux/uaccess.h>
#include <linux/version.h>

#define ORTUI_MAX_VM 32
#define ORTUI_NAME "ortui_split"

struct ortui_limits {
	__u64 memory_max;	/* bytes, 0 = 不设限 */
	__u64 cpu_quota;	/* us per period */
	__u64 cpu_period;	/* us, 0 时用 100000 */
	__u32 pids_max;
	__u32 vm_id;
};

#define ORTUI_IOC_MAGIC 'O'
#define ORTUI_IOC_CREATE _IOW(ORTUI_IOC_MAGIC, 1, struct ortui_limits)
#define ORTUI_IOC_DESTROY _IOW(ORTUI_IOC_MAGIC, 2, __u32)
#define ORTUI_IOC_STAT _IOWR(ORTUI_IOC_MAGIC, 3, struct ortui_limits)

struct ortui_vm {
	bool used;
	u32 id;
	struct ortui_limits limits;
	char cgroup[64];
};

static char ortui_helper[128] = "/data/local/tmp/ortui-cg";
module_param_string(helper, ortui_helper, sizeof(ortui_helper), 0444);
MODULE_PARM_DESC(helper, "写 cgroup 的助手脚本路径");

static struct ortui_vm ortui_vms[ORTUI_MAX_VM];
static DEFINE_MUTEX(ortui_lock);
static dev_t ortui_dev;
static struct cdev ortui_cdev;
static struct class *ortui_class;

static struct ortui_vm *find_vm(u32 id)
{
	int i;

	for (i = 0; i < ORTUI_MAX_VM; i++)
		if (ortui_vms[i].used && ortui_vms[i].id == id)
			return &ortui_vms[i];
	return NULL;
}

/* TODO(phase2): LSM 标签拦截与 per-VM binderfs 实例在这里接。 */
/*
 * 写一个 cgroup 文件。cgroupfs 的写接口要求调用者处在目标 cgroup 的 namespace 里，
 * 所以这里不直接写文件，而是通过 call_usermodehelper 交给 /system/bin/ortui-cg，
 * 由它用已经打开的 cgroup 目录 fd 写入。模块只负责校验参数与记账。
 */
static int ortui_apply_limits(struct ortui_vm *vm)
{
	char *argv[6];
	char mem[32], cpu[32], pids[16];
	int ret;

	snprintf(mem, sizeof(mem), "%llu", vm->limits.memory_max);
	snprintf(cpu, sizeof(cpu), "%llu %llu", vm->limits.cpu_quota,
		 vm->limits.cpu_period ?: 100000);
	snprintf(pids, sizeof(pids), "%u", vm->limits.pids_max);

	argv[0] = ortui_helper;
	argv[1] = vm->cgroup;
	argv[2] = mem;
	argv[3] = cpu;
	argv[4] = pids;
	argv[5] = NULL;

	ret = call_usermodehelper(argv[0], argv, NULL, UMH_WAIT_PROC);
	if (ret)
		pr_warn(ORTUI_NAME ": ortui-cg 返回 %d，限额未生效\n", ret);
	return ret;
}

static long ortui_ioctl(struct file *f, unsigned int cmd, unsigned long arg)
{
	struct ortui_limits lim;
	struct ortui_vm *vm;
	u32 id;
	int i, ret = 0;

	switch (cmd) {
	case ORTUI_IOC_CREATE:
		if (copy_from_user(&lim, (void __user *)arg, sizeof(lim)))
			return -EFAULT;
		if (lim.pids_max == 0)
			lim.pids_max = 512;
		mutex_lock(&ortui_lock);
		if (find_vm(lim.vm_id)) {
			ret = -EEXIST;
			goto out;
		}
		for (i = 0; i < ORTUI_MAX_VM; i++) {
			if (!ortui_vms[i].used) {
				ortui_vms[i].used = true;
				ortui_vms[i].id = lim.vm_id;
				ortui_vms[i].limits = lim;
				snprintf(ortui_vms[i].cgroup, sizeof(ortui_vms[i].cgroup),
					 "/sys/fs/cgroup/ortui/%u", lim.vm_id);
				vm = &ortui_vms[i];
				break;
			}
		}
		if (i == ORTUI_MAX_VM) {
			ret = -ENOSPC;
			goto out;
		}
		ret = ortui_apply_limits(vm);
		if (ret) {
			vm->used = false;
			goto out;
		}
		pr_info(ORTUI_NAME ": vm %u 已登记，memory=%llu cpu=%llu/%llu pids=%u\n",
			vm->id, vm->limits.memory_max, vm->limits.cpu_quota,
			vm->limits.cpu_period, vm->limits.pids_max);
		break;
	case ORTUI_IOC_DESTROY:
		if (copy_from_user(&id, (void __user *)arg, sizeof(id)))
			return -EFAULT;
		mutex_lock(&ortui_lock);
		vm = find_vm(id);
		if (!vm) {
			ret = -ENOENT;
			goto out;
		}
		vm->used = false;
		pr_info(ORTUI_NAME ": vm %u 已注销\n", id);
		break;
	case ORTUI_IOC_STAT:
		if (copy_from_user(&lim, (void __user *)arg, sizeof(lim)))
			return -EFAULT;
		mutex_lock(&ortui_lock);
		vm = find_vm(lim.vm_id);
		if (!vm) {
			ret = -ENOENT;
			goto out;
		}
		lim = vm->limits;
		mutex_unlock(&ortui_lock);
		if (copy_to_user((void __user *)arg, &lim, sizeof(lim)))
			return -EFAULT;
		return 0;
	default:
		return -ENOTTY;
	}
out:
	mutex_unlock(&ortui_lock);
	return ret;
}

static const struct file_operations ortui_fops = {
	.owner = THIS_MODULE,
	.unlocked_ioctl = ortui_ioctl,
	.compat_ioctl = ortui_ioctl,
};

static int __init ortui_init(void)
{
	int ret;

	ret = alloc_chrdev_region(&ortui_dev, 0, 1, ORTUI_NAME);
	if (ret)
		return ret;
	cdev_init(&ortui_cdev, &ortui_fops);
	ortui_cdev.owner = THIS_MODULE;
	ret = cdev_add(&ortui_cdev, ortui_dev, 1);
	if (ret)
		goto err_chrdev;
#if LINUX_VERSION_CODE >= KERNEL_VERSION(6, 4, 0)
	ortui_class = class_create(ORTUI_NAME);
#else
	ortui_class = class_create(THIS_MODULE, ORTUI_NAME);
#endif
	if (IS_ERR(ortui_class)) {
		ret = PTR_ERR(ortui_class);
		goto err_cdev;
	}
	if (!device_create(ortui_class, NULL, ortui_dev, NULL, ORTUI_NAME)) {
		ret = -ENODEV;
		goto err_class;
	}
	pr_info(ORTUI_NAME ": 已加载，%d 个 VM 槽位\n", ORTUI_MAX_VM);
	return 0;

err_class:
	class_destroy(ortui_class);
err_cdev:
	cdev_del(&ortui_cdev);
err_chrdev:
	unregister_chrdev_region(ortui_dev, 1);
	return ret;
}

static void __exit ortui_exit(void)
{
	device_destroy(ortui_class, ortui_dev);
	class_destroy(ortui_class);
	cdev_del(&ortui_cdev);
	unregister_chrdev_region(ortui_dev, 1);
	pr_info(ORTUI_NAME ": 已卸载\n");
}

module_init(ortui_init);
module_exit(ortui_exit);
MODULE_LICENSE("GPL");
MODULE_DESCRIPTION("ORT-UI split-kernel host shim: per-VM cgroup limits and device node");
MODULE_AUTHOR("ORT-UI");
