// SPDX-License-Identifier: GPL-2.0-only
/* op13-cvchg 2.5.0, src/cvchg.c (groups A-G). Copyright (C) 2025-2026 aapplle
 * Modified by AstriaFR for ACol on 2026-12-29. One protocol per load, controlled via acol_charge.c.
 * 2026-12-30: Adapted group G for opt-in PPS sessions and verified teardown.
 * Device counts and measurements in the imported comments describe upstream tests only.
 * Original source SHA-256: caf0ced3840a775f3a32d49b42a1c4e61b10f2806ff8d469f7b341bd2a320f1c */
#include <linux/atomic.h>
#include <linux/irqflags.h>
#include <linux/kernel.h>
#include <linux/kprobes.h>
#include <linux/module.h>
#include <linux/moduleparam.h>
#include <linux/types.h>

/* 手写 itoa：只读参数的格式化，避免引入 scnprintf 的未导出符号 */
static int int_str(char *buf, int v)
{
	char rev[12];
	unsigned int u;
	int n = 0, r = 0, i;

	if (v < 0) {
		buf[n++] = '-';
		u = 0U - (unsigned int)v;
	} else {
		u = (unsigned int)v;
	}

	if (u == 0U) {
		buf[n++] = '0';
		return n;
	}

	while (u > 0U) {
		rev[r++] = '0' + (u % 10U);
		u /= 10U;
	}
	for (i = r - 1; i >= 0; i--)
		buf[n++] = rev[i];

	return n;
}

static void puc_restore_all(void);

/* ============================================================================
 * 满充投票屏蔽（full_hook）—— 把第三方 PPS / UFCS 的"满充退出"推迟到 4560mV
 *
 * 背景（见 报告/CI、BF）：
 *   - PPS 满充判定内联在 oplus_pps_monitor_work，读 pps_full_*（cool/normal_sw=4500、
 *     normal_hw=4540、warm=4130），去抖后向 PPS_DISABLE 投 CHG_FULL_VOTER=1，
 *     并向 PPS_NOT_ALLOW 投 CHG_FULL_COOL_VOTER；这两票是"退出 PPS"的两道门。
 *   - UFCS 满充判定在 oplus_ufcs_monitor_work（三方组 4500/4500/4540，原厂组 4600/4600/4610，
 *     warm 4130），同样投 UFCS_DISABLE 的 CHG_FULL_VOTER。
 *   - 这些阈值只在 probe 时解析进 chip 字段，运行期没有 sysfs 回写口；用户态 force 会
 *     压掉整条 votable 的全部 voter（含安全保护），不可用于常驻。
 *
 * 注入点：vote(votable, client_name, en, val)（oplus_chg_v2 的 LOCAL 符号，kallsyms 可见）
 *   双重白名单过滤：
 *     1) votable->name 严格限定为 PPS_DISABLE / PPS_NOT_ALLOW / UFCS_DISABLE / UFCS_NOT_ALLOW；
 *     2) client 为 CHG_FULL_VOTER 时，将入参 en(x2) 置 0（撤票）；
 *        client 为 CHG_FULL_COOL_VOTER 或 CHG_FULL_WARM_VOTER 时，将入参 en(x2) 置 0 且清 val(x3)=0；
 *        真机实测确认 PPS_NOT_ALLOW 与 UFCS_NOT_ALLOW 均为 type=Min，清 en=0 撤票可避免保留
 *        en=1,val=0 时经 Min 聚合屏蔽 BTB_TEMP_OVER / BATT_TEMP 等同 votable 安全票。
 *   ⇒ 注意：刻意不拦截 UFCS_DISABLE 的 SWITCH_TEMP_RANGE（反汇编证实其切入时已将状态置 0x13 且
 *     将温区索引清 0，强拦会卡死在 0x13 每 500ms 重复下发 4000mA PDO + msleep(200)；放行后
 *     oplus_ufcs_switch_check_work 会在 ~2s 内自清并重入，而 CHG_FULL_WARM_VOTER 已拦截，
 *     配合 puc_pre 抬高 strategy_temp_warm 末档 4130->4570mV 即可跨 44.5℃ 稳跑 9V）。
 *   ⇒ 其余 votable（CHG_DISABLE / VOOC_DISABLE 等）及同 votable 内其余安全 voter
 *     （IBAT_OVER/BATT_TEMP/BTB_TEMP/CP_OFFLINE/NO_DATA/TIMEOUT…）全部保持原样。
 *
 * fail-safe：
 *   - 默认 full_hook=0，仅由ACol 后台 在 ENGAGE 接管期显式置 1；
 *   - 若指针不合法（NULL / 非内核空间 / ERR_PTR），只累加 full_seen、不修改任何寄存器；
 *   - 真正的电压收口与温度保护由ACol 后台 负责（FAILSAFE 及 FULL_HOOK_MAX_TEMP 默认 49.5℃、
 *     切协议/释放/退出时均立即将 full_hook 置 0 交还内核）。
 * ==========================================================================*/
static bool full_hook;

static bool full_debug;

static atomic_t full_seen    = ATOMIC_INIT(0); /* vote() 被调用次数 */
static atomic_t full_blocked = ATOMIC_INIT(0); /* 实际改写次数 */

#define KADDR_MIN 0xffff000000000000UL
#define KADDR_MAX ((unsigned long)-4095UL)

/* 统一内核指针校验：排除 NULL、用户态/非规范地址以及 ERR_PTR(-4095..-1) */
static inline bool kaddr_valid(unsigned long p)
{
	return p >= KADDR_MIN && p < KADDR_MAX;
}

/* 通用纯内联 IRQ 自旋锁（零新增导出符号，供 puc / warm / svooc 共用） */
static inline void cv_irq_lock(atomic_t *lockv, unsigned long *flags)
{
	local_irq_save(*flags);
	while (atomic_cmpxchg_acquire(lockv, 0, 1) != 0)
		cpu_relax();
}

static inline void cv_irq_unlock(atomic_t *lockv, unsigned long flags)
{
	atomic_set_release(lockv, 0);
	local_irq_restore(flags);
}

static bool kname_eq(const char *p, const char *lit, int len)
{
	int i;
	char c;

	if (!kaddr_valid((unsigned long)p))
		return false;
	for (i = 0; i < len; i++) {
		c = READ_ONCE(p[i]);
		if (c != lit[i])
			return false;
	}
	return true;
}

/* 前置声明：字节读取助手（定义在文件后半部） */
static int puc_rd(void *dst, const void *src, size_t n);
static unsigned long puc_rd_u64(const void *src);
static u32 puc_rd_u32(const void *src);

/* 读取并校验 votable->name（+0x0，见 oplus_chg_v2 votable_name(): ldr x0, [x0]） */
static const char *vote_read_name(unsigned long votable)
{
	unsigned long name_ptr;

	if (!kaddr_valid(votable) || (votable & 7))
		return NULL;
	name_ptr = puc_rd_u64((const void *)votable);
	return kaddr_valid(name_ptr) ? (const char *)name_ptr : NULL;
}

/* 严格校验 votable->name，仅放行 PPS_DISABLE / PPS_NOT_ALLOW / UFCS_DISABLE / UFCS_NOT_ALLOW */
static bool vote_target_votable(unsigned long votable)
{
	const char *name = vote_read_name(votable);

	if (!name)
		return false;
	return acol_proto == 8 ?
	       kname_eq(name, "PPS_DISABLE", 12) ||
	       kname_eq(name, "PPS_NOT_ALLOW", 14) :
	       kname_eq(name, "UFCS_DISABLE", 13) ||
	       kname_eq(name, "UFCS_NOT_ALLOW", 15);
}

/* SVOOC 专属白名单（仅当 svooc_full_hook=1 时启用，绝不影响 UFCS/PPS 隔离边界） */
static int svooc_warm_hook;
static int warm_hook;
static atomic_t svooc_req_lvl      = ATOMIC_INIT(0);
static atomic_t svooc_poisoned     = ATOMIC_INIT(0);
static bool svooc_full_hook;
static atomic_t svooc_full_blocked = ATOMIC_INIT(0);

static bool vote_target_vooc_votable(unsigned long votable)
{
	const char *name = vote_read_name(votable);

	if (!name)
		return false;
	return kname_eq(name, "VOOC_DISABLE", 13) ||
	       kname_eq(name, "VOOC_NOT_ALLOW", 15);
}

static int cv_register_kprobe_mod(struct kprobe *kp, const char *mod_sym, const char *plain_sym);

static int vote_pre(struct kprobe *kp, struct pt_regs *regs)
{
	const char *client = (const char *)regs->regs[1];	/* x1 = client name */
	unsigned long votable = (unsigned long)regs->regs[0];	/* x0 = votable */
	bool fh = READ_ONCE(full_hook);
	bool sfh = READ_ONCE(svooc_full_hook) && atomic_read(&svooc_req_lvl) && !atomic_read(&svooc_poisoned);

	if (!fh && !sfh)
		return 0;

	if (fh) {
		bool is_full, is_cw;

		atomic_inc(&full_seen);
		is_full = kname_eq(client, "CHG_FULL_VOTER", 15);
		is_cw   = READ_ONCE(warm_hook) && !is_full && (kname_eq(client, "CHG_FULL_COOL_VOTER", 20) ||
				       kname_eq(client, "CHG_FULL_WARM_VOTER", 20));
		if ((is_full || is_cw) && ((u32)regs->regs[2] & 1u) &&
		    vote_target_votable(votable)) {
			regs->regs[2] = 0;		/* en = 0（明确撤票，防 VOTE_MIN 副效应）*/
			if (is_cw)
				regs->regs[3] = 0;	/* COOL/WARM 同步清 val=0，防锁死 NOT_ALLOW */
			atomic_inc(&full_blocked);
			if (READ_ONCE(full_debug))
				pr_info("acol_charge: block %s (en->0%s)\n",
					client, is_cw ? " val->0" : "");
			return 0;
		}
	}

	if (sfh && ((u32)regs->regs[2] & 1u)) {
		if ((kname_eq(client, "CHG_FULL_VOTER", 15) ||
		     (READ_ONCE(svooc_warm_hook) && (kname_eq(client, "CHG_FULL_COOL_VOTER", 20) ||
		     kname_eq(client, "WARM_FULL_VOTER", 16)))) &&
		    vote_target_vooc_votable(votable)) {
			regs->regs[2] = 0;
			regs->regs[3] = 0;
			atomic_inc(&svooc_full_blocked);
			if (READ_ONCE(full_debug))
				pr_info("acol_charge: block SVOOC %s (en->0 val->0)\n", client);
		}
	}
	return 0;
}

static struct kprobe vote_kp = {
	.symbol_name = "oplus_chg_v2:vote",
	.pre_handler = vote_pre,
};

static bool vote_kp_ok;

static int full_stat_get(char *buf, const struct kernel_param *kp)
{
	int n = 0;

	n += int_str(buf + n, atomic_read(&full_seen));
	buf[n++] = ' ';
	n += int_str(buf + n, atomic_read(&full_blocked));
	buf[n++] = ' ';
	n += int_str(buf + n, vote_kp_ok ? 1 : 0);
	buf[n++] = '\n';
	return n;
}

static const struct kernel_param_ops full_stat_ops = { .get = full_stat_get };
module_param_cb(full_stat, &full_stat_ops, NULL, 0444);

/* ============================================================================
 * 阶梯表运行期改写参数（见下方 puc_kp）
 *   ladder_hook  0 = 关闭并恢复原表；1 = 改写末档 target_vbat；2 = UFCS PR 全表改写（默认 0）
 *   ladder_vbat  目标电压 mV（默认 4570 = 原厂 UFCS 末档值；强制校验 4400..4600）
 *   ladder_probe 1 = 打印曲线末档行（诊断用，默认 0）
 * ==========================================================================*/
static int puc_hook_set(const char *val, const struct kernel_param *kp);
static int puc_hook_get(char *buf, const struct kernel_param *kp);
static const struct kernel_param_ops __maybe_unused puc_hook_ops = { .set = puc_hook_set, .get = puc_hook_get };
static int ladder_hook;   /* 0=off, 1=last-row, 2=all-rows (UFCS PR) */

static int ladder_vbat = 4570;

static int ladder_vbat_set(const char *val, const struct kernel_param *kp)
{
	int v = 0, ret = kstrtoint(val, 0, &v);

	if (ret)
		return ret;
	if (v < 4400 || v > 4600)
		return -EINVAL;
	WRITE_ONCE(ladder_vbat, v);
	return 0;
}

static int ladder_vbat_get(char *buf, const struct kernel_param *kp)
{
	int n = int_str(buf, READ_ONCE(ladder_vbat));

	buf[n++] = '\n';
	return n;
}

static const struct kernel_param_ops __maybe_unused ladder_vbat_ops = {
	.set = ladder_vbat_set,
	.get = ladder_vbat_get,
};

static bool ladder_probe;

/* 调试用：忽略校验中毒状态强制改写（默认 0）*/
static const bool ladder_force = false;

/* ============================================================================
 * PPS/UFCS 阶梯表运行期改写（ladder_hook）—— 离线 RE 结论
 *
 * puc_strategy_get_data(puc, out)（copy2，实际由 vtable 调用）：
 *   puc + g_desc_off     -> curve_desc { rows@+0x0, num@+0x8 }
 *                           （g_desc_off 随小版本变化：如 C15=0x2f0 / C16.0.5=0x310 / C16.0.10 & C17=0x378）
 *   puc + g_desc_off + 8 -> cur_level（档位索引）
 *   row = rows + cur_level * 0x14；行结构 5×u32（20B），其中 row[1](+0x04) = target_vbat，
 *   row[3](+0x0c) = flags（bit0=1 标示末档）
 *   推进条件：vbat > row[cur].target_vbat -> cur++；cur >= num -> "curve exit"
 *
 * 所以"改表"= 把**最后一行的 target_vbat** 抬高至 ladder_vbat（默认 4570mV）：
 *   index 到 num-1 就停住，不再越界 -> 不打印 curve exit -> PPS/UFCS 不退。
 *
 * 定位方式：默认通过全局唯一锚点 puc2_strategy_register 动态解析 copy2 入口地址与 g_desc_off；
 * ==========================================================================*/
#define PUC_ROW_SZ      0x14
#define PUC_ROW_VBAT    0x04

/* 前置声明：入口序言校验 */
static bool puc_entry_ok(u32 insn);

/* ============================================================================
 * 跨版本锚点自定位
 * 问题：puc_strategy_get_data 有两份同名 LOCAL 函数，vtable 用第二份；两份的 delta
 *       每个小版本都不同（实测 0x2654/0x26f0/0x260c/0x2698/0x2d1c/0x2f3c），
 *       结构体偏移也不同（0x2f0 / 0x310 / 0x378）。硬编码必然失效。
 * 做法：puc2_strategy_register 在全部已知版本（C15~C17）里都是唯一的 36 字节 GLOBAL 函数，
 *       其前几条指令用 adrp + add(sh=0) 装载 v2 描述符地址；desc+0x38 就是 get_data 指针。
 *       于是完全不依赖 delta / 结构表，OTA 后自动跟。任一步失败 -> 不注册钩子（fail-closed）。
 * ==========================================================================*/
static unsigned long g_puc_addr;   /* 解析出的 get_data 实际地址 */
static int g_desc_off;
static int g_ladder_src;           /* 0=未启用 1=锚点 */

static u32 cv_rd32(unsigned long a)
{
	u32 v = 0;

	puc_rd(&v, (const void *)a, 4);
	return v;
}

/* adrp Xd, imm ; add Xd, Xd, #imm12 (sh=0) -> 绝对地址 */
static unsigned long cv_adrp_add(unsigned long pc, u32 adrp, u32 add)
{
	long immhi = (long)((adrp >> 5) & 0x7FFFFu);
	long immlo = (long)((adrp >> 29) & 0x3u);
	long imm = (immhi << 2) | immlo;

	if (imm & (1L << 20))
		imm -= (1L << 21);
	imm <<= 12;
	return (pc & ~0xFFFUL) + (unsigned long)imm + (unsigned long)((add >> 10) & 0xFFFu);
}

static unsigned long cv_anchor_desc(unsigned long fn)
{
	u32 w[8];
	int i;

	for (i = 0; i < 8; i++)
		w[i] = cv_rd32(fn + i * 4);
	for (i = 0; i + 1 < 8; i++) {
		if ((w[i] & 0x9F000000u) != 0x90000000u)		/* adrp */
			continue;
		if ((w[i + 1] & 0xFFC00000u) != 0x91000000u)	/* add Xd, Xn, #imm12, lsl #0 (sh=0) */
			continue;
		if ((w[i] & 0x1Fu) != (w[i + 1] & 0x1Fu))		/* Rd 相同 */
			continue;
		if ((w[i] & 0x1Fu) != ((w[i + 1] >> 5) & 0x1Fu))/* Rn == Rd */
			continue;
		return cv_adrp_add(fn + i * 4, w[i], w[i + 1]);
	}
	return 0;
}

/* 在 get_data 入口 64 条指令内找来自 puc（x0 或其 mov xM,x0 别名）的
 * ldr Xt,[base,#o1] 与随后同基址家族 ldr Wt,[base,#o1+8]（验证 curve_desc + cur_level 布局）。
 * 跨 C15~C17 7 个实机 OTA 镜像已验证：w[i] 均以 x0 为基址，w[j] 以 x0 或 x20(mov x20,x0) 为基址。 */
static bool cv_fingerprint(unsigned long fn, int *desc_off)
{
	u32 w[64];
	u32 base_mask = 1u << 0; /* 已知持有 puc 指针的寄存器位图，初始仅含 x0 */
	int i, j;

	for (i = 0; i < 64; i++)
		w[i] = cv_rd32(fn + i * 4);
	for (i = 0; i < 64; i++) {
		int o1;
		u32 rn1;

		/* 记录序言中 mov xRd, x0（即 orr xRd, xzr, x0: 0xAA0003E0 | Rd）*/
		if ((w[i] & 0xFFFFFFE0u) == 0xAA0003E0u) {
			u32 rd = w[i] & 0x1Fu;

			if (rd < 31)
				base_mask |= (1u << rd);
			continue;
		}
		if ((w[i] & 0xFFC00000u) != 0xF9400000u)	/* ldr Xt,[Xn,#imm] */
			continue;
		rn1 = (w[i] >> 5) & 0x1Fu;
		if (rn1 != 0 && !(base_mask & (1u << rn1)))	/* 基址必须为 x0 或其别名 */
			continue;
		o1 = (int)(((w[i] >> 10) & 0xFFFu) * 8);
		if (o1 < 0x180 || o1 > 0x800)
			continue;
		{
			u32 inner_mask = base_mask;

			for (j = i + 1; j < 64; j++) {
				int o2;
				u32 rn2;

				if ((w[j] & 0xFFFFFFE0u) == 0xAA0003E0u) {
					u32 rd = w[j] & 0x1Fu;

					if (rd < 31)
						inner_mask |= (1u << rd);
					continue;
				}
				if ((w[j] & 0xFFC00000u) != 0xB9400000u)/* ldr Wt,[Xm,#imm] */
					continue;
				rn2 = (w[j] >> 5) & 0x1Fu;
				if (!(inner_mask & (1u << rn2)))	/* 与 puc 同源基址 */
					continue;
				o2 = (int)(((w[j] >> 10) & 0xFFFu) * 4);
				if (o2 != o1 + 8)
					continue;
				*desc_off = o1;
				return true;
			}
		}
	}
	return false;
}

/* 行步长指纹：函数体内应出现 mov w?,#0x14 */
static bool cv_has_stride(unsigned long fn)
{
	u32 w[64];
	int i;

	for (i = 0; i < 64; i++)
		w[i] = cv_rd32(fn + i * 4);
	for (i = 0; i < 64; i++)
		if ((w[i] & 0xFF800000u) == 0x52800000u && ((w[i] >> 5) & 0xFFFFu) == 0x14u)
			return true;
	return false;
}

/* 返回 0 且 g_puc_addr 非 0 表示锚点解析成功。
 * 兼容 SM8750 (desc+0x38) 及启用 CONFIG_OPLUS_DYNAMIC_CONFIG_CHARGER 的 SM8850 (desc+0x40)：
 * 自动探测候选偏移 {0x38, 0x40, 0x48, 0x30} 并结合入口/结构/步长三重指纹 fail-closed 校验。*/
static int cv_resolve_puc(void)
{
	static const unsigned long gd_offs[] = { 0x38, 0x40, 0x48, 0x30 };
	struct kprobe anchor = { 0 };
	unsigned long an, desc, gd = 0, matched_off = 0;
	int doff = 0, i;

	if (cv_register_kprobe_mod(&anchor, "oplus_chg_v2:puc2_strategy_register",
				   "puc2_strategy_register")) {
		pr_err("acol_charge: anchor puc2_strategy_register 不可解析\n");
		return -ENOENT;
	}
	an = (unsigned long)anchor.addr;
	unregister_kprobe(&anchor);

	if (!kaddr_valid(an) || (an & 3)) {
		pr_err("acol_charge: anchor 地址非法 %#lx\n", an);
		return -EINVAL;
	}
	desc = cv_anchor_desc(an);
	if (!kaddr_valid(desc) || (desc & 7)) {
		pr_err("acol_charge: anchor desc 解码失败 %#lx\n", desc);
		return -EINVAL;
	}
	for (i = 0; i < (int)ARRAY_SIZE(gd_offs); i++) {
		unsigned long cand = puc_rd_u64((const void *)(desc + gd_offs[i]));
		int cand_doff = 0;

		if (!kaddr_valid(cand) || (cand & 3))
			continue;
		if (!puc_entry_ok(cv_rd32(cand)))
			continue;
		if (!cv_fingerprint(cand, &cand_doff))
			continue;
		if (!cv_has_stride(cand))
			continue;
		gd = cand;
		doff = cand_doff;
		matched_off = gd_offs[i];
		break;
	}
	if (!gd) {
		pr_err("acol_charge: anchor get_data/指纹未匹配 (desc=%#lx)\n", desc);
		return -EINVAL;
	}
	g_puc_addr = gd;
	g_desc_off = doff;
	g_ladder_src = 1;
	pr_info("acol_charge: anchor ok get_data=%px (desc+%#lx) desc_off=%#x\n",
		(void *)gd, matched_off, g_desc_off);
	return 0;
}

static atomic_t puc_calls = ATOMIC_INIT(0);
static atomic_t puc_patch = ATOMIC_INIT(0);

#define PUC_MAXROWS   32
#define PUC_MAXSAVE   512

/* 注意：本内核手工 symvers 仅导出 11 个基础符号（含 memcpy/memset，不含
 * copy_from_kernel_nofault / _raw_spin_lock_irqsave / scnprintf）。
 * 因此这里用纯内联指令实现关中断 + acquire/release 自旋锁以及字节读，
 * 零新增未导出符号；安全边界由「严格指针/值域校验 + 不可恢复错误 fail-closed」保障。*/

struct puc_save {
	unsigned long addr;
	u32 orig;
	u32 patched;
};
static struct puc_save puc_saved[PUC_MAXSAVE];
static int puc_saved_n; /* 仅在 puc_lock 保护下读写 */

/* 关本地中断 + acquire/release 自旋锁（纯 inline 指令，不引入 _raw_spin_lock_irqsave）：
 * - local_irq_save 防止进程上下文（sysfs 写 ladder_hook=0）持锁期间被同核中断/抢占进 kprobe 死锁；
 * - atomic_cmpxchg_acquire / atomic_set_release 确保 ARM64 弱内存序下 puc_saved[] 与
 *   target_vbat 写回对多核完全可见，杜绝撕裂读与关钩子 TOCTOU。*/
static atomic_t puc_lockv = ATOMIC_INIT(0);

static inline void puc_lock(unsigned long *flags)   { cv_irq_lock(&puc_lockv, flags); }
static inline void puc_unlock(unsigned long flags)  { cv_irq_unlock(&puc_lockv, flags); }

/* 1 = 不可恢复错误（入口序言不符或原值保存表已满），永久停写（fail-closed）；
 * 曲线内容或指针异常仅走 puc_skip 跳过本次，不置 poison。*/
static atomic_t puc_poisoned = ATOMIC_INIT(0);
static atomic_t puc_skipped = ATOMIC_INIT(0);
static atomic_t puc_skip_reason = ATOMIC_INIT(0);
static atomic_t puc_orig_last_vbat = ATOMIC_INIT(0);
static bool puc_skip_logged;

static void puc_poison(const char *why)
{
	if (atomic_xchg(&puc_poisoned, 1) == 0)
		pr_err("acol_charge: puc disabled (%s) -> 停写；调试可写 ladder_force=1\n", why);
}

/* 运行期"这条曲线不符合预期" -> 跳过本次改写，不停写。首次打印具体原因与数值。*/
static int puc_skip(int reason, const char *why, u32 num, u32 extra)
{
	atomic_inc(&puc_skipped);
	atomic_set(&puc_skip_reason, reason);
	if (!READ_ONCE(puc_skip_logged)) {
		WRITE_ONCE(puc_skip_logged, true);
		pr_info("acol_charge: puc skip curve (%s) num=%u extra=%u -> 本次不改写\n",
			why, num, extra);
	}
	return 0;
}

/* A poisoned session cannot be rearmed. */

static int puc_rd(void *dst, const void *src, size_t n)
{
	u8 *d = (u8 *)dst;
	const u8 *s = (const u8 *)src;
	size_t i;

	if (!n || !kaddr_valid((unsigned long)src) ||
	    n > KADDR_MAX - (unsigned long)src)
		return -EINVAL;

	for (i = 0; i < n; i++)
		d[i] = READ_ONCE(s[i]);
	return 0;
}

static unsigned long puc_rd_u64(const void *src)
{
	unsigned long v = 0;

	puc_rd(&v, src, sizeof(v));
	return v;
}

static u32 puc_rd_u32(const void *src)
{
	u32 v = 0;

	puc_rd(&v, src, sizeof(v));
	return v;
}

static struct puc_save *puc_find_saved_locked(unsigned long addr)
{
	int i;

	for (i = 0; i < puc_saved_n && i < PUC_MAXSAVE; i++) {
		if (puc_saved[i].addr == addr)
			return &puc_saved[i];
	}
	return NULL;
}

/* 写前保存原值（调用方必须已持 puc_lock）；返回 false 表示保存表已满，调用方必须拒绝写入 */
static bool puc_save_orig_locked(unsigned long addr, u32 orig, u32 patched)
{
	struct puc_save *ent = puc_find_saved_locked(addr);

	if (ent) {
		/* 同一地址再次更新：保留最初 orig，更新 patched */
		ent->patched = patched;
		return true;
	}
	/* N6：保存表已满时拒绝写入，绝不"继续改但记不下原值"（否则无法恢复）*/
	if (puc_saved_n >= PUC_MAXSAVE)
		return false;

	puc_saved[puc_saved_n].addr = addr;
	puc_saved[puc_saved_n].orig = orig;
	puc_saved[puc_saved_n].patched = patched;
	WRITE_ONCE(puc_saved_n, puc_saved_n + 1);
	return true;
}

/* A field already reset by the driver is clean. Only exchange our own value.
 * An unchanged third value is external; an unstable readback remains unresolved. */
enum acol_result { ACOL_RESTORED, ACOL_REPLACED, ACOL_UNRESOLVED };

static enum acol_result acol_release_word(u32 *addr, u32 written, u32 stock)
{
	u32 before = READ_ONCE(*addr), after;

	if (before == written)
		before = cmpxchg(addr, written, stock);
	after = READ_ONCE(*addr);
	if (after == stock)
		return ACOL_RESTORED;
	if (before == after && after != written)
		return ACOL_REPLACED;
	return ACOL_UNRESOLVED;
}

/* 恢复全部已改写行（调用方必须已持 puc_lock；严禁在关中断临界区内调用 printk）*/
static void puc_restore_all_locked(int *restored, int *skipped, unsigned long *first_skip)
{
	int i, done = 0, skip = 0;
	unsigned long skip_addr = 0;

	for (i = 0; i < puc_saved_n && i < PUC_MAXSAVE; i++) {
		struct puc_save *row = &puc_saved[i];
		enum acol_result result;

		if (!row->addr)
			continue;
		result = kaddr_valid(row->addr) && !(row->addr & 3) && KADDR_MAX - row->addr >= sizeof(u32) ?
			acol_release_word((u32 *)row->addr, row->patched, row->orig) : ACOL_UNRESOLVED;
		if (result == ACOL_RESTORED)
			done++;
		else if (result == ACOL_REPLACED)
			atomic_inc(&acol_replaced);
		else {
			if (!skip_addr)
				skip_addr = row->addr;
			skip++;
		}
		row->addr = 0;
	}
	WRITE_ONCE(puc_saved_n, 0);
	atomic_add(done, &acol_restored);
	atomic_add(skip, &acol_skipped);
	*restored = done;
	*skipped = skip;
	*first_skip = skip_addr;
}

static void puc_restore_log(int done, int skip, unsigned long first_skip)
{
	if (skip)
		pr_warn("acol_charge: restore skipped %d row(s) (value changed, first=%px)\n",
			skip, (void *)first_skip);
	if (done)
		pr_info("acol_charge: ladder table restored (%d rows)\n", done);
}

static void puc_restore_all(void)
{
	int done = 0, skip = 0;
	unsigned long flags, first_skip = 0;

	puc_lock(&flags);
	puc_restore_all_locked(&done, &skip, &first_skip);
	puc_unlock(flags);
	puc_restore_log(done, skip, first_skip);
}

/* ladder_hook 参数：
 *   写 0 = 在同一 puc_lock 下置 0 并恢复全部已改写行，消除与 puc_pre 的 TOCTOU 竞态；
 *   写 1 = 仅改写末档（旧架构 UFCS / 全部 PPS）；若此前为模式 2 则先原子还原全表再切模式 1；
 *   写 2 = UFCS PR 全表模式（改写表内所有 target_vbat >= 4000 的行，解除 vbat_target_by_ibus 锁压）。
 *   （均不清 poison，清 poison 需显式写 ladder_reset=1）。*/
static int puc_hook_set(const char *val, const struct kernel_param *kp)
{
	int v = 0, ret = kstrtoint(val, 0, &v);
	int done = 0, skip = 0, prev;
	unsigned long flags, first_skip = 0;

	if (ret)
		return ret;
	if (v < 0 || v > 2)
		return -EINVAL;
	puc_lock(&flags);
	prev = READ_ONCE(ladder_hook);
	WRITE_ONCE(ladder_hook, v);
	if (v == 0 || (prev == 2 && v == 1))
		puc_restore_all_locked(&done, &skip, &first_skip);
	puc_unlock(flags);
	puc_restore_log(done, skip, first_skip);
	return 0;
}

static int puc_hook_get(char *buf, const struct kernel_param *kp)
{
	int n = int_str(buf, READ_ONCE(ladder_hook));

	buf[n++] = '\n';
	return n;
}

/* 读路径统一经 puc_rd 逐行校验（仅占 20B 栈帧，避免在 kprobe 栈上分配 640B 数组），
 * 先全表校验再持锁原子保存并写入，任一异常均跳过或 fail-closed。*/
static int puc_pre(struct kprobe *kp, struct pt_regs *regs)
{
	unsigned long puc = (unsigned long)regs->regs[0];
	unsigned long desc, rows;
	u32 num, prev_ibus = 0, row[5];
	int mode, want, i;
	bool need_patch = false;
	bool has_saved;

	/* Both protocols share this strategy. Only a dispatch from this
	 * session's verified monitor work item may change the table. */
	struct work_struct *work = current_work();

	if (!work || !acol_monitor || (unsigned long)READ_ONCE(work->func) != acol_monitor)
		return 0;
	mode = READ_ONCE(ladder_hook);
	if (mode <= 0 || !kaddr_valid(puc) || (puc & 7))
		return 0;

	atomic_inc(&puc_calls);

	if (atomic_read(&puc_poisoned) && !READ_ONCE(ladder_force))
		return 0;

	desc = puc_rd_u64((const void *)(puc + (unsigned long)g_desc_off));
	if (!kaddr_valid(desc) || (desc & 7))
		return puc_skip(1, "curve_desc ptr", 0, (u32)desc);
	rows = puc_rd_u64((const void *)desc);
	num  = puc_rd_u32((const void *)(desc + 0x8));
	if (!kaddr_valid(rows) || (rows & 3))
		return puc_skip(2, "rows ptr", num, (u32)rows);
	if (num < 1 || num > PUC_MAXROWS)
		return puc_skip(3, "num out of range", num, PUC_MAXROWS);

	want = READ_ONCE(ladder_vbat);
	has_saved = READ_ONCE(puc_saved_n) > 0;

	/* 全表逐行校验：
	 * 行布局（共 0x14 = 20B，5×u32，struct puc_strategy_data 源码确认）：
	 *   row[0] (+0x00): target_vbus (mV, 合法 0..22000，兼容 11V/15V/20V)
	 *   row[1] (+0x04): target_vbat (mV, 合法 3800..4700；11 款机型 normal_high 允许局部微降)
	 *   row[2] (+0x08): target_ibus (mA, 合法 0..20000，逐行单调不增；54 机型 93586 张表 100% 满足)
	 *   row[3] (+0x0c): flags（仅低 3 位有效，末档 bit0 必须置 1）
	 *   row[4] (+0x10): target_time
	 * 循环正常结束时，row[0..4] 即为末档行（num - 1）。*/
	for (i = 0; i < (int)num; i++) {
		puc_rd(row, (const void *)(rows + (unsigned long)i * PUC_ROW_SZ), PUC_ROW_SZ);
		if (row[1] < 3800 || row[1] > 4700 || row[2] > 20000 ||
		    row[0] > 22000 || (row[3] & ~7u))
			return puc_skip(4, "row range", num, row[1]);
		if (i && row[2] > prev_ibus)
			return puc_skip(5, "row order", num, row[2]);
		prev_ibus = row[2];
		if ((mode == 2 || i == (int)num - 1) &&
		    row[1] >= 4000 && want >= 4400 && want <= 4600 &&
		    (want > (int)row[1] || (want < (int)row[1] && has_saved)))
			need_patch = true;
	}
	if (!(row[3] & 1u))
		return puc_skip(6, "last flag bit0 not set", num, row[3]);

	if (!need_patch && (!has_saved || (int)row[1] != want))
		atomic_set(&puc_orig_last_vbat, (int)row[1]);

	if (READ_ONCE(ladder_probe) && (atomic_read(&puc_calls) % 50) == 0)
		pr_info("acol_charge: puc num=%u mode=%d last=[%u %u %u %u]\n",
			num, mode, row[0], row[1], row[2], row[3]);

	/* target_vbat 改写（模式 1 仅改末档；模式 2 改全表 >=4000mV 行以解除 UFCS PR vbat_target_by_ibus 锁压；
	 * 支持已保存槽位 [orig, 4600] 双向热更新；二次检查 ladder_hook + 保存原值 + 写入同一把锁）*/
	if (need_patch) {
		unsigned long flags;
		u32 first_orig = 0, obs_orig_last = 0;
		int cur_mode = 0, patched_now = 0;
		bool table_full = false;

		puc_lock(&flags);
		cur_mode = READ_ONCE(ladder_hook);
		if (cur_mode > 0 &&
		    (!atomic_read(&puc_poisoned) || READ_ONCE(ladder_force))) {
			int start = (cur_mode == 2) ? 0 : (int)num - 1;
			unsigned long last_a = rows + (unsigned long)(num - 1) * PUC_ROW_SZ + PUC_ROW_VBAT;
			struct puc_save *last_ent = puc_find_saved_locked(last_a);

			obs_orig_last = last_ent ? last_ent->orig : puc_rd_u32((const void *)last_a);

			for (i = start; i < (int)num; i++) {
				unsigned long a = rows + (unsigned long)i * PUC_ROW_SZ + PUC_ROW_VBAT;
				u32 cur_vbat = puc_rd_u32((const void *)a);
				struct puc_save *ent = puc_find_saved_locked(a);

				if (ent) {
					if ((cur_vbat == ent->patched || cur_vbat == ent->orig) &&
					    want >= (int)ent->orig && want <= 4600 &&
					    want != (int)cur_vbat) {
						ent->patched = (u32)want;
						WRITE_ONCE(*(u32 *)a, (u32)want);
						if (!patched_now)
							first_orig = cur_vbat;
						patched_now++;
					}
				} else if (cur_vbat >= 4000 && want > (int)cur_vbat && want <= 4600) {
					if (puc_save_orig_locked(a, cur_vbat, (u32)want)) {
						WRITE_ONCE(*(u32 *)a, (u32)want);
						if (!patched_now)
							first_orig = cur_vbat;
						patched_now++;
					} else {
						table_full = true;
						break;
					}
				}
			}
		}
		puc_unlock(flags);

		if (obs_orig_last >= 3800 && obs_orig_last <= 4700)
			atomic_set(&puc_orig_last_vbat, (int)obs_orig_last);
		if (table_full)
			puc_poison("save table full");
		if (patched_now > 0) {
			atomic_add(patched_now, &puc_patch);
			pr_info("acol_charge: puc %s vbat %u -> %d (rows=%d/%u mode=%d)\n",
				cur_mode == 2 ? "all-row" : "last-row",
				first_orig, want, patched_now, num, cur_mode);
		}
	}

	return 0;
}

/* 确认注入点确实落在函数入口（避免 OTA 后 offset 落到函数中段）*/
static bool puc_entry_ok(u32 insn)
{
	/* 只接受"函数入口风格"的首指令（AArch64 编码精确掩码）：
	 *   paciasp 0xD503233F / pacibsp 0xD503237F
	 *   bti c 0xD503245F / bti j 0xD503249F / bti jc 0xD50324DF
	 *   stp x29,x30,[sp,#-N]!  (insn & 0xFFC07FFF) == 0xA9807BFD
	 *   sub sp,sp,#N           (insn & 0xFF8003FF) == 0xD10003FF  <- 必须 Rn=Rd=SP
	 *   mov x29,sp             0x910003FD */
	switch (insn) {
	case 0xD503233F:
	case 0xD503237F:
	case 0xD503245F:
	case 0xD503249F:
	case 0xD50324DF:
	case 0x910003FD:
		return true;
	default:
		break;
	}
	if ((insn & 0xFFC07FFFu) == 0xA9807BFDu)
		return true;
	if ((insn & 0xFF8003FFu) == 0xD10003FFu)
		return true;
	return false;
}

static struct kprobe puc_kp = {
	.pre_handler = puc_pre,
};

static bool puc_kp_ok;

static int puc_stat_get(char *buf, const struct kernel_param *kp)
{
	int n = 0;

	n += int_str(buf + n, atomic_read(&puc_calls));
	buf[n++] = ' ';
	n += int_str(buf + n, atomic_read(&puc_patch));
	buf[n++] = ' ';
	n += int_str(buf + n, puc_kp_ok ? 1 : 0);
	buf[n++] = ' ';
	n += int_str(buf + n, atomic_read(&puc_poisoned));
	buf[n++] = ' ';
	n += int_str(buf + n, g_ladder_src);
	buf[n++] = ' ';
	n += int_str(buf + n, g_desc_off);
	buf[n++] = ' ';
	n += int_str(buf + n, atomic_read(&puc_skipped));
	buf[n++] = ' ';
	n += int_str(buf + n, atomic_read(&puc_skip_reason));
	buf[n++] = ' ';
	n += int_str(buf + n, atomic_read(&puc_orig_last_vbat));
	buf[n++] = '\n';
	return n;
}

static const struct kernel_param_ops puc_stat_ops = { .get = puc_stat_get };
module_param_cb(puc_stat, &puc_stat_ops, NULL, 0444);

/* ============================================================================
 * 钩子 C：WARM 温区门槛运行期可逆改写（warm_hook，统一 44.0℃ -> 49.5℃）
 *
 * 背景（反汇编 C14~C17 多代 oplus_chg_v2.ko 确认）：
 *   - UFCS / PPS 的 44.5℃ 触发 SWITCH_TEMP_RANGE(0x13)、44.5℃ 进入 WARM(0x11) 投
 *     CHG_FULL_WARM_VOTER、以及重入检查 shell_temp > 43.0℃ 投 BATT_TEMP_VOTER 锁死 5V，
 *     全部同源读取堆结构体 chip->limits 中的一对相邻配置字段：
 *       default_*_normal_high_temp (初值 440) 与 *_normal_high_temp (初值 440，紧邻 +4 为
 *       *_batt_over_high_temp = 500/510/530，紧邻 -4 为 *_normal_low_temp = 350)。
 *   - oplus_chg_v2.ko 在 vendor_dlkm 极早期即完成 probe()，运行期不再调用 OF 读取函数，
 *     因此无法在用户态启动后靠 kretprobe(of_property_read_variable_u32_array) 拦截；
 *     改为运行期直接定位并改写堆上该对字段，同时保留 50.0/51.0℃+ 原厂过温强杀，且支持
 *     warm_hook=0 / 高温 49.5℃ 交还 / rmmod 时持锁原子写回原值 440（零残留）。
 *
 * 跨版本零硬编码自定位（全代高通/天玑固件静态验证零误判）：
 *   1) 对 oplus_{ufcs,pps}_monitor_work 扫至下一个 paciasp/pacibsp（上限 6144 指令，
 *      辅以 normal_range / init+reset 回退）：
 *      全函数唯一出现成对滞回三指令：
 *        ldr wR, [xBase, #nh] ; add wR, wR, #10 ; str wR, [xBase, #nh]
 *        ldr wR, [xBase, #nh] ; sub wR, wR, #10 ; str wR, [xBase, #nh]
 *      的偏移即 nh_off；向 nh_off 重复回写的源偏移即 def_off（delta = nh_off - def_off）。
 *   2) 为覆盖“冷插电在 44~49℃ 尚未进入 monitor_work 就先被重入检查拦截”的边界，额外解析：
 *      - UFCS：oplus_ufcs_gauge_update_work（5V 下每 5s 运行）中 ldr+sub #10 偏移；
 *      - PPS ：oplus_pps_charge_allow_check（重入前执行）中 ldr+sub #10 最大偏移；
 *      用同一 delta 推出 def_off，与 monitor_work 共享同一个协议槽位（指向同一堆地址）。
 *   3) ColorOS 17.0.2.30x+ 新状态机（monitor_work 无滞回指令）回退到 normal_range / init+reset
 *      解析 chip 基址偏移；UFCS 与 PPS 均再从周期运行的 monitor_work 序言 sub xR, x0, #work_off
 *      反解 work 偏移并迁移探针到 monitor_work（多候选时按被当作 x0 实参传入调用的次数消歧）。
 * ==========================================================================*/
#define WARM_TARGET_TEMP      495	/* 全机型/全协议统一 49.5℃ 安全上限（保留原厂 500/510/530 OVER_HIGH 红线，同时保证 35.0℃ 壳温注入满足 |ΔT|<=14.9℃）*/
#define WARM_SCAN_MAX_INSNS   6144	/* 0x6000B，覆盖高通/天玑 C14~C17 超长 monitor_work（实测最高 4961 条）*/
#define WARM_SUB10_MAX_INSNS  256	/* 0x400B，覆盖 gauge_update / allow_check */
#define WARM_MAX_CANDS        16

enum {
	WARM_SLOT_UFCS = 0,
	WARM_SLOT_PPS  = 1,
	WARM_SLOT_VOOC = 2,
	WARM_SLOT_VPHY = 3,
	WARM_SLOT_NUM  = 4,
};

struct warm_slot {
	const char *tag;
	unsigned long def_addr;
	unsigned long nh_addr;
	unsigned long hi_addr;
	s32 orig_def, orig_nh;
	s32 over_high;
	s32 target_temp;
	bool captured;
	bool active;
	bool poisoned;
	bool canary_logged;
};

static struct warm_slot warm_slots[WARM_SLOT_NUM] = {
	[WARM_SLOT_UFCS] = { .tag = "ufcs" },
	[WARM_SLOT_PPS]  = { .tag = "pps"  },
	[WARM_SLOT_VOOC] = { .tag = "vooc" },
	[WARM_SLOT_VPHY] = { .tag = "vphy" },
};

static atomic_t warm_lockv   = ATOMIC_INIT(0);
static atomic_t warm_calls   = ATOMIC_INIT(0);
static atomic_t warm_patched = ATOMIC_INIT(0);
static atomic_t warm_skipped = ATOMIC_INIT(0);

static inline void warm_lock(unsigned long *flags)  { cv_irq_lock(&warm_lockv, flags); }
static inline void warm_unlock(unsigned long flags) { cv_irq_unlock(&warm_lockv, flags); }

static int warm_hook_set(const char *val, const struct kernel_param *kp);
static int warm_hook_get(char *buf, const struct kernel_param *kp);
static const struct kernel_param_ops __maybe_unused warm_hook_ops = {
	.set = warm_hook_set,
	.get = warm_hook_get,
};

static bool warm_debug;

/* 解析出的各注入点偏移 */
static int g_ufcs_mon_nh, g_ufcs_mon_def;
static int g_ufcs_gw_nh,  g_ufcs_gw_def;
static int g_pps_mon_nh,  g_pps_mon_def;
static int g_pps_ac_nh,   g_pps_ac_def;

static bool warm_ufcs_mon_ok, warm_ufcs_gw_ok;
static bool warm_pps_mon_ok,  warm_pps_ac_ok;
static bool warm_pps_on_monitor_work;

static inline bool a64_is_ldr_w(u32 w)   { return (w & 0xFFC00000u) == 0xB9400000u; }
static inline bool a64_is_str_w(u32 w)   { return (w & 0xFFC00000u) == 0xB9000000u; }
static inline bool a64_is_add_wi(u32 w)  { return (w & 0xFFC00000u) == 0x11000000u; }
static inline bool a64_is_sub_wi(u32 w)  { return (w & 0xFFC00000u) == 0x51000000u; }
static inline u32  a64_rd(u32 w)         { return w & 0x1Fu; }
static inline u32  a64_rn(u32 w)         { return (w >> 5) & 0x1Fu; }
static inline u32  a64_rm(u32 w)         { return (w >> 16) & 0x1Fu; }
static inline u32  a64_imm12(u32 w)      { return (w >> 10) & 0xFFFu; }
static inline bool a64_is_ret(u32 w)     { return (w & 0xFFFFFC1Fu) == 0xD65F0000u || w == 0xD65F0FFFu; }

static inline bool a64_is_branch(u32 w)
{
	u32 b = (w >> 24) & 0xFFu;

	return (b >= 0x14u && b <= 0x17u) || (b >= 0x94u && b <= 0x97u) ||
	       b == 0x54u || b == 0x34u || b == 0x35u || b == 0x36u || b == 0x37u ||
	       b == 0xB4u || b == 0xB5u || b == 0xB6u || b == 0xB7u || b == 0xD6u;
}

static inline bool a64_is_pac_entry(u32 w)
{
	return w == 0xD503233Fu || w == 0xD503237Fu;
}

/* 扫描函数前 24 条指令，收集持有 x0 参数的基址寄存器位图（x0 及 mov xR, x0 别名；
 * 兼容 Clang 19+ shrink-wrapping：函数入口非 paciasp 时允许跳过前 12 条内的首个本函数 paciasp） */
static u32 warm_scan_base_mask(unsigned long fn, int max_n)
{
	u32 mask = 1u << 0;
	int i, lim = max_n < 24 ? max_n : 24;
	bool saw_pac = a64_is_pac_entry(cv_rd32(fn));

	for (i = 0; i < lim; i++) {
		u32 w = cv_rd32(fn + (unsigned long)i * 4);

		if (i > 0 && a64_is_pac_entry(w)) {
			if (!saw_pac && i <= 12) {
				saw_pac = true;
				continue;
			}
			break;
		}
		if ((w & 0xFFFFFFE0u) == 0xAA0003E0u) {
			u32 rd = w & 0x1Fu;

			if (rd < 31)
				mask |= (1u << rd);
		}
	}
	return mask;
}

/* 统计函数有效指令数（遇下一函数 paciasp/pacibsp 停止，硬封顶 max_n；
 * 兼容 Clang 19+ shrink-wrapping：跳过前 12 条内延后出现的本函数自身 paciasp） */
static int warm_fn_insns(unsigned long fn, int max_n)
{
	int i;
	bool saw_pac;

	if (max_n <= 1)
		return max_n;
	saw_pac = a64_is_pac_entry(cv_rd32(fn));
	for (i = 1; i < max_n; i++) {
		if (a64_is_pac_entry(cv_rd32(fn + (unsigned long)i * 4))) {
			if (!saw_pac && i <= 12) {
				saw_pac = true;
				continue;
			}
			return i;
		}
	}
	return max_n;
}

/* 从 oplus_{ufcs,pps}_monitor_work 中反解 nh_off 与 def_off（零硬编码，fail-closed） */
static bool warm_scan_monitor_work(unsigned long fn, int *nh_out, int *def_out)
{
	int n_insns = warm_fn_insns(fn, WARM_SCAN_MAX_INSNS);
	u32 base_mask = warm_scan_base_mask(fn, n_insns);
	int add_offs[WARM_MAX_CANDS], sub_offs[WARM_MAX_CANDS];
	int n_add = 0, n_sub = 0;
	int def_offs[WARM_MAX_CANDS], def_cnts[WARM_MAX_CANDS];
	int n_def = 0;
	int nh_off = -1, nh_matches = 0;
	int best_def = -1, best_cnt = 0;
	int i, j, k;

	if (n_insns < 32)
		return false;

	/* 允许 ldr -> add/sub #10 -> str 之间穿插 0..2 条非分支、不覆写 rt/br 的指令
	 * （兼容 Linux 6.1 Clang 17 在 ldr 与 add/sub 间调度 adrp，同时保持 6.6/6.12/6.18 零误报） */
	for (i = 0; i + 2 < n_insns; i++) {
		u32 w0 = cv_rd32(fn + (unsigned long)i * 4);
		u32 rt, br;
		int off, d1, d2, op_idx = -1, op_kind = 0;

		if (!a64_is_ldr_w(w0))
			continue;
		br = a64_rn(w0);
		if (!(base_mask & (1u << br)))
			continue;
		rt = a64_rd(w0);
		off = (int)(a64_imm12(w0) * 4);

		for (d1 = 1; d1 <= 3 && i + d1 < n_insns; d1++) {
			u32 w1 = cv_rd32(fn + (unsigned long)(i + d1) * 4);

			if (a64_is_branch(w1))
				break;
			if (a64_is_add_wi(w1) && a64_rd(w1) == rt &&
			    a64_rn(w1) == rt && a64_imm12(w1) == 10u) {
				op_idx = i + d1;
				op_kind = 1;
				break;
			}
			if (a64_is_sub_wi(w1) && a64_rd(w1) == rt &&
			    a64_rn(w1) == rt && a64_imm12(w1) == 10u) {
				op_idx = i + d1;
				op_kind = -1;
				break;
			}
			if (!a64_is_str_w(w1) && (a64_rd(w1) == rt || a64_rd(w1) == br))
				break;
		}
		if (op_idx < 0)
			continue;

		for (d2 = 1; d2 <= 3 && op_idx + d2 < n_insns; d2++) {
			u32 w2 = cv_rd32(fn + (unsigned long)(op_idx + d2) * 4);

			if (a64_is_branch(w2))
				break;
			if (a64_is_str_w(w2) && a64_rn(w2) == br &&
			    a64_rd(w2) == rt && (int)(a64_imm12(w2) * 4) == off) {
				if (op_kind > 0) {
					if (n_add < WARM_MAX_CANDS)
						add_offs[n_add++] = off;
				} else {
					if (n_sub < WARM_MAX_CANDS)
						sub_offs[n_sub++] = off;
				}
				break;
			}
			if (!a64_is_str_w(w2) && (a64_rd(w2) == rt || a64_rd(w2) == br))
				break;
		}
	}

	/* 必须恰有 1 个偏移同时存在 +10 与 -10 滞回读写 */
	for (i = 0; i < n_add; i++) {
		bool in_sub = false, dup = false;

		for (j = 0; j < i; j++)
			if (add_offs[j] == add_offs[i])
				dup = true;
		if (dup)
			continue;
		for (j = 0; j < n_sub; j++)
			if (sub_offs[j] == add_offs[i]) {
				in_sub = true;
				break;
			}
		if (in_sub) {
			nh_off = add_offs[i];
			nh_matches++;
		}
	}
	if (nh_matches != 1 || nh_off < 0x100)
		return false;

	/* 反向追踪所有 str wR, [xBase, #nh_off] 的源 ldr wR, [xBase, #doff] */
	for (i = 0; i < n_insns; i++) {
		u32 w = cv_rd32(fn + (unsigned long)i * 4);
		u32 treg, br;
		int low_k;

		if (!a64_is_str_w(w))
			continue;
		br = a64_rn(w);
		if (!(base_mask & (1u << br)) || (int)(a64_imm12(w) * 4) != nh_off)
			continue;
		treg = a64_rd(w);
		low_k = i > 13 ? i - 13 : 0;
		for (k = i - 1; k >= low_k; k--) {
			u32 wk = cv_rd32(fn + (unsigned long)k * 4);

			if (a64_is_ldr_w(wk) && a64_rd(wk) == treg) {
				if (a64_rn(wk) == br) {
					int doff = (int)(a64_imm12(wk) * 4);
					int diff = nh_off - doff;

					if (diff >= 0x18 && diff <= 0x80) {
						bool found = false;

						for (j = 0; j < n_def; j++) {
							if (def_offs[j] == doff) {
								def_cnts[j]++;
								found = true;
								break;
							}
						}
						if (!found && n_def < WARM_MAX_CANDS) {
							def_offs[n_def] = doff;
							def_cnts[n_def] = 1;
							n_def++;
						}
					}
				}
				break;
			}
			/* 若目标寄存器被算术/立即数/mov 覆写则终止该条回溯 */
			if (((wk & 0x7F800000u) == 0x11000000u ||
			     (wk & 0x7F800000u) == 0x51000000u ||
			     (wk & 0x7F800000u) == 0x52800000u) && a64_rd(wk) == treg)
				break;
			if ((wk & 0xFFE0FFE0u) == 0x2A0003E0u && a64_rd(wk) == treg)
				break;
		}
	}

	for (j = 0; j < n_def; j++) {
		if (def_cnts[j] > best_cnt) {
			best_cnt = def_cnts[j];
			best_def = def_offs[j];
		}
	}
	if (best_cnt < 2 || best_def < 0)
		return false;

	*nh_out = nh_off;
	*def_out = best_def;
	return true;
}

/* ColorOS 17.0.2.30x+ 驱动把温区状态机从 monitor_work 拆入 set_current_temp_normal_range(chip)：
 *  1) 函数体内恰有 1 处 ldr wR,[xBase,#nh] -> (0..2非分支非覆写指令) -> sub wR,wR,#10 -> str wR,[xBase,#nh]；
 *  2) 反向追踪 str wR,[xBase,#nh] 到源 ldr wR,[xBase,#def]，要求 nh - def ∈ [0x18, 0x80] 且出现 >= 2 次。 */
static bool warm_scan_normal_range(unsigned long fn, int *nh_out, int *def_out)
{
	int n_insns = warm_fn_insns(fn, 1024);
	u32 base_mask = warm_scan_base_mask(fn, n_insns);
	int sub_offs[WARM_MAX_CANDS];
	int n_sub = 0;
	int def_offs[WARM_MAX_CANDS], def_cnts[WARM_MAX_CANDS];
	int n_def = 0;
	int nh_off = -1, nh_uniq = 0;
	int best_def = -1, best_cnt = 0;
	int i, j, k;

	if (n_insns < 32)
		return false;

	for (i = 0; i + 2 < n_insns; i++) {
		u32 w0 = cv_rd32(fn + (unsigned long)i * 4);
		u32 rt, br;
		int off, d1, d2, op_idx = -1;

		if (!a64_is_ldr_w(w0))
			continue;
		br = a64_rn(w0);
		if (!(base_mask & (1u << br)))
			continue;
		rt = a64_rd(w0);
		off = (int)(a64_imm12(w0) * 4);

		for (d1 = 1; d1 <= 3 && i + d1 < n_insns; d1++) {
			u32 w1 = cv_rd32(fn + (unsigned long)(i + d1) * 4);

			if (a64_is_branch(w1))
				break;
			if (a64_is_sub_wi(w1) && a64_rd(w1) == rt &&
			    a64_rn(w1) == rt && a64_imm12(w1) == 10u) {
				op_idx = i + d1;
				break;
			}
			if (!a64_is_str_w(w1) && (a64_rd(w1) == rt || a64_rd(w1) == br))
				break;
		}
		if (op_idx < 0)
			continue;

		for (d2 = 1; d2 <= 3 && op_idx + d2 < n_insns; d2++) {
			u32 w2 = cv_rd32(fn + (unsigned long)(op_idx + d2) * 4);

			if (a64_is_branch(w2))
				break;
			if (a64_is_str_w(w2) && a64_rn(w2) == br &&
			    a64_rd(w2) == rt && (int)(a64_imm12(w2) * 4) == off) {
				if (n_sub < WARM_MAX_CANDS)
					sub_offs[n_sub++] = off;
				break;
			}
			if (!a64_is_str_w(w2) && (a64_rd(w2) == rt || a64_rd(w2) == br))
				break;
		}
	}

	for (i = 0; i < n_sub; i++) {
		bool dup = false;

		for (j = 0; j < i; j++)
			if (sub_offs[j] == sub_offs[i])
				dup = true;
		if (dup)
			continue;
		nh_off = sub_offs[i];
		nh_uniq++;
	}
	if (nh_uniq != 1 || nh_off < 0x100)
		return false;

	for (i = 0; i < n_insns; i++) {
		u32 w = cv_rd32(fn + (unsigned long)i * 4);
		u32 treg, br;
		int low_k;

		if (!a64_is_str_w(w))
			continue;
		br = a64_rn(w);
		if (!(base_mask & (1u << br)) || (int)(a64_imm12(w) * 4) != nh_off)
			continue;
		treg = a64_rd(w);
		low_k = i > 15 ? i - 15 : 0;
		for (k = i - 1; k >= low_k; k--) {
			u32 wk = cv_rd32(fn + (unsigned long)k * 4);

			if (a64_is_ldr_w(wk) && a64_rd(wk) == treg) {
				if (a64_rn(wk) == br) {
					int doff = (int)(a64_imm12(wk) * 4);
					int diff = nh_off - doff;

					if (diff >= 0x18 && diff <= 0x80) {
						bool found = false;

						for (j = 0; j < n_def; j++) {
							if (def_offs[j] == doff) {
								def_cnts[j]++;
								found = true;
								break;
							}
						}
						if (!found && n_def < WARM_MAX_CANDS) {
							def_offs[n_def] = doff;
							def_cnts[n_def] = 1;
							n_def++;
						}
					}
				}
				break;
			}
			if (((wk & 0x7F800000u) == 0x11000000u ||
			     (wk & 0x7F800000u) == 0x51000000u ||
			     (wk & 0x7F800000u) == 0x52800000u) && a64_rd(wk) == treg)
				break;
			if ((wk & 0xFFE0FFE0u) == 0x2A0003E0u && a64_rd(wk) == treg)
				break;
		}
	}

	for (j = 0; j < n_def; j++) {
		if (def_cnts[j] > best_cnt) {
			best_cnt = def_cnts[j];
			best_def = def_offs[j];
		}
	}
	if (best_cnt < 2 || best_def < 0)
		return false;

	*nh_out = nh_off;
	*def_out = best_def;
	return true;
}

/* 第三级回退：针对未来固件将 reset_temp_range 完全外联、不再内联入 set_current_temp_normal_range 的场景。
 *  1) 扫描 oplus_{ufcs,pps}_init_normal_high_temp_range(chip=x0, temp=w1) 中紧跟 cmn #-22 / cmp w1 的
 *     连续 ldr wR,[x0,#o]（2..4 项），最大偏移即 nh_off；
 *  2) 追踪叶函数 oplus_{ufcs,pps}_reset_temp_range(chip=x0)（至首个 ret），定位精确拷贝到 nh_off 的源 def_off。 */
static bool warm_scan_init_and_reset(unsigned long fn_init, unsigned long fn_rst,
				     int *nh_out, int *def_out)
{
	u32 base_init, base_rst;
	int offs[8], n_offs = 0;
	int reg_w[32], reg_x[32], reg_addr[32];
	int nh_off = -1, def_off = -1;
	int i, j, d;

	if (!fn_init || !fn_rst)
		return false;
	base_init = warm_scan_base_mask(fn_init, 48);
	base_rst = warm_scan_base_mask(fn_rst, 48);

	for (i = 0; i < 48; i++) {
		u32 w = cv_rd32(fn_init + (unsigned long)i * 4);
		u32 rt;
		int o;
		bool cmp_ok = false, dup = false;

		if (i > 0 && a64_is_pac_entry(w))
			break;
		if (a64_is_str_w(w))
			break;
		if ((w & 0xFFC00000u) == 0x91000000u && (base_init & (1u << a64_rn(w))))
			break;
		if (!a64_is_ldr_w(w) || !(base_init & (1u << a64_rn(w))))
			continue;
		rt = a64_rd(w);
		o = (int)(a64_imm12(w) * 4);
		if (o < 0x100)
			continue;
		for (d = 1; d <= 4 && i + d < 48; d++) {
			u32 wd = cv_rd32(fn_init + (unsigned long)(i + d) * 4);

			if (a64_is_ret(wd))
				break;
			if ((wd & 0xFFFFFC1Fu) == 0x3100581Fu && a64_rn(wd) == rt) {
				cmp_ok = true;
				break;
			}
			if ((wd & 0xFFE0FC1Fu) == 0x6B00001Fu &&
			    ((a64_rn(wd) == rt && a64_rm(wd) == 1u) ||
			     (a64_rn(wd) == 1u && a64_rm(wd) == rt))) {
				cmp_ok = true;
				break;
			}
		}
		if (!cmp_ok)
			continue;
		for (j = 0; j < n_offs; j++)
			if (offs[j] == o)
				dup = true;
		if (!dup && n_offs < 8)
			offs[n_offs++] = o;
	}
	if (n_offs < 2 || n_offs > 4)
		return false;
	for (i = 0; i < n_offs; i++) {
		for (j = i + 1; j < n_offs; j++) {
			if (offs[j] < offs[i]) {
				int tmp = offs[i];

				offs[i] = offs[j];
				offs[j] = tmp;
			}
		}
	}
	nh_off = offs[n_offs - 1];
	if (nh_off - offs[n_offs - 2] != 4)
		return false;

	for (i = 0; i < 32; i++) {
		reg_w[i] = -1;
		reg_x[i] = -1;
		reg_addr[i] = -1;
	}
	for (i = 0; i < 48; i++) {
		u32 w = cv_rd32(fn_rst + (unsigned long)i * 4);
		u32 rn = a64_rn(w), rd = a64_rd(w);

		if (i > 0 && a64_is_pac_entry(w))
			break;
		if (a64_is_ret(w))
			break;
		if ((w & 0xFFC00000u) == 0x91000000u && (base_rst & (1u << rn))) {
			reg_addr[rd] = (int)a64_imm12(w);
			reg_w[rd] = -1;
			reg_x[rd] = -1;
		} else if (a64_is_ldr_w(w)) {
			if (base_rst & (1u << rn))
				reg_w[rd] = (int)(a64_imm12(w) * 4);
			else if (reg_addr[rn] >= 0 && a64_imm12(w) == 0u)
				reg_w[rd] = reg_addr[rn];
			else
				reg_w[rd] = -1;
			reg_x[rd] = -1;
			reg_addr[rd] = -1;
		} else if ((w & 0xFFC00000u) == 0xF9400000u) {
			if (base_rst & (1u << rn))
				reg_x[rd] = (int)(a64_imm12(w) * 8);
			else if (reg_addr[rn] >= 0 && a64_imm12(w) == 0u)
				reg_x[rd] = reg_addr[rn];
			else
				reg_x[rd] = -1;
			reg_w[rd] = -1;
			reg_addr[rd] = -1;
		} else if ((w & 0xFFE00C00u) == 0xF8400000u) {
			int simm9 = (int)((w >> 12) & 0x1FFu);

			if (simm9 & 0x100)
				simm9 -= 0x200;
			reg_x[rd] = (reg_addr[rn] >= 0) ? (reg_addr[rn] + simm9) : -1;
			reg_w[rd] = -1;
			reg_addr[rd] = -1;
		} else if (a64_is_str_w(w)) {
			int dst = (base_rst & (1u << rn)) ? (int)(a64_imm12(w) * 4) :
				  ((reg_addr[rn] >= 0 && a64_imm12(w) == 0u) ? reg_addr[rn] : -1);

			if (dst == nh_off && reg_w[rd] >= 0) {
				def_off = reg_w[rd];
				break;
			}
		} else if ((w & 0xFFC00000u) == 0xF9000000u) {
			int dst = (base_rst & (1u << rn)) ? (int)(a64_imm12(w) * 8) :
				  ((reg_addr[rn] >= 0 && a64_imm12(w) == 0u) ? reg_addr[rn] : -1);

			if (dst >= 0 && reg_x[rd] >= 0) {
				if (dst == nh_off) {
					def_off = reg_x[rd];
					break;
				}
				if (dst + 4 == nh_off) {
					def_off = reg_x[rd] + 4;
					break;
				}
			}
		}
	}
	if (def_off < 0 || (nh_off - def_off) < 0x18 || (nh_off - def_off) > 0x80)
		return false;

	*nh_out = nh_off;
	*def_out = def_off;
	return true;
}

/* 扫描 monitor_work 序言前 24 条指令（遇首个分支/调用或下一函数 paciasp 停止，兼容 Clang 19+
 * shrink-wrapping 延后出现的首个本函数 paciasp），查找 sub xRd, x0, #imm（container_of 偏移）。
 * 单候选直接采用（兼容旧固件）；ColorOS 17.0.2.30x+ 新状态机可能出现多个候选
 * （如 PPS 序言：x24 = x0 - 0x120/0x140 为 &chip->wired_topic，x20 = x0 - 0x170/0x190 才是 chip
 * 基址），此时仅统计各候选寄存器被当作 64 位指针实参传入调用（mov x0, xR）的次数，
 * 最高票唯一且非零才接受，否则 fail-closed（写前仍有四重内存指纹兜底）。 */
static bool warm_scan_work_off(unsigned long fn, int *work_off)
{
	int cand_off[4], cand_reg[4], cand_uses[4];
	int n_cand = 0, n_insns, best = -1, best_cnt = 0;
	bool tie = false;
	bool saw_pac = a64_is_pac_entry(cv_rd32(fn));
	int i, j;

	for (i = 0; i < 24; i++) {
		u32 w = cv_rd32(fn + (unsigned long)i * 4);
		u32 rd;
		int imm;

		if (i > 0 && a64_is_pac_entry(w)) {
			if (!saw_pac && i <= 12) {
				saw_pac = true;
				continue;
			}
			break;
		}
		if (a64_is_branch(w))
			break;
		if ((w & 0xFFC003E0u) != 0xD1000000u)
			continue;
		rd = w & 0x1Fu;
		imm = (int)((w >> 10) & 0xFFFu);
		if (rd == 31u || imm < 0x80)
			continue;
		for (j = 0; j < n_cand; j++) {
			if (cand_reg[j] == (int)rd)
				break;
		}
		if (j < n_cand) {
			if (cand_off[j] != imm)
				return false;	/* 同一寄存器出现多个 container_of 偏移，指纹不可信 */
			continue;
		}
		if (n_cand >= 4)
			return false;
		cand_reg[n_cand] = (int)rd;
		cand_off[n_cand] = imm;
		cand_uses[n_cand] = 0;
		n_cand++;
	}
	if (n_cand == 0)
		return false;
	if (n_cand == 1) {
		*work_off = cand_off[0];
		return true;
	}

	n_insns = warm_fn_insns(fn, WARM_SCAN_MAX_INSNS);
	for (i = 0; i < n_insns; i++) {
		u32 w = cv_rd32(fn + (unsigned long)i * 4);
		u32 rm;

		if ((w & 0xFFE0FFE0u) != 0xAA0003E0u)	/* 仅统计 64 位指针实参 mov x0, xR */
			continue;
		rm = a64_rm(w);
		for (j = 0; j < n_cand; j++) {
			if (cand_reg[j] == (int)rm)
				cand_uses[j]++;
		}
	}
	for (j = 0; j < n_cand; j++) {
		if (cand_uses[j] > best_cnt) {
			best_cnt = cand_uses[j];
			best = j;
			tie = false;
		} else if (cand_uses[j] == best_cnt) {
			tie = true;
		}
	}
	if (best < 0 || best_cnt == 0 || tie)
		return false;
	*work_off = cand_off[best];
	return true;
}

/* 从 gauge_update_work / charge_allow_check 中找 ldr wR,[xBase,#off]; sub wR,wR,#10 最大偏移 */
static bool warm_scan_sub10(unsigned long fn, int *nh_out)
{
	int n_insns = warm_fn_insns(fn, WARM_SUB10_MAX_INSNS);
	u32 base_mask = warm_scan_base_mask(fn, n_insns);
	int best = -1;
	int i;

	if (n_insns < 16)
		return false;

	for (i = 0; i + 1 < n_insns; i++) {
		u32 w0 = cv_rd32(fn + (unsigned long)i * 4);
		u32 w1;

		if (!a64_is_ldr_w(w0))
			continue;
		if (!(base_mask & (1u << a64_rn(w0))))
			continue;
		w1 = cv_rd32(fn + (unsigned long)(i + 1) * 4);
		if (a64_is_sub_wi(w1) && a64_imm12(w1) == 10u &&
		    a64_rn(w1) == a64_rd(w0) && a64_rd(w1) == a64_rd(w0)) {
			int off = (int)(a64_imm12(w0) * 4);

			if (off > best)
				best = off;
		}
	}
	if (best < 0x100)
		return false;
	*nh_out = best;
	return true;
}

static inline bool warm_val_near(s32 v, s32 ref)
{
	return v >= ref - 20 && v <= ref + 20;
}

/* Caller holds warm_lock. Restore each owned field independently so a changed
 * neighbour cannot hide a still-patched threshold. Only a healthy slot with
 * an intact default may claim the driver's normal hysteresis adjustment. */
static enum acol_result warm_restore_slot_locked(struct warm_slot *s)
{
	s32 *def = (s32 *)s->def_addr, *nh = (s32 *)s->nh_addr;
	s32 current_def = READ_ONCE(*def), current_nh = READ_ONCE(*nh);
	bool hysteresis = !s->poisoned && current_def == s->target_temp &&
			  READ_ONCE(*(s32 *)s->hi_addr) == s->over_high &&
			  warm_val_near(current_nh, s->target_temp);

	enum acol_result a = acol_release_word((u32 *)def, s->target_temp, s->orig_def);
	enum acol_result b = acol_release_word((u32 *)nh, hysteresis ? current_nh : s->target_temp, s->orig_nh);

	s->active = false;
	if (a == ACOL_UNRESOLVED || b == ACOL_UNRESOLVED ||
	    READ_ONCE(*def) == s->target_temp ||
	    (s->orig_nh != s->target_temp && READ_ONCE(*nh) == s->target_temp))
		return ACOL_UNRESOLVED;
	if (a == ACOL_REPLACED || b == ACOL_REPLACED) {
		s->poisoned = true;
		return ACOL_REPLACED;
	}
	return ACOL_RESTORED;
}

/* 写前对单个协议槽位做四重连续内存值域校验并写目标温度（需已持 warm_lock） */
static int warm_apply_slot_locked(struct warm_slot *s, unsigned long def_a,
				  unsigned long nh_a, unsigned long hi_a,
				  s32 *out_lo, s32 *out_hi,
				  s32 *out_def, s32 *out_tgt)
{
	s32 v_lo, v_nh, v_hi, v_def, tgt;

	if (!s->captured) {
		/* ColorOS 17.0.2.30x+ 在 normal_low_temp 与 normal_high_temp 间新增了 2 个可选子温区
		 * （normal_mid / normal_high_pre），DT 未配置时内核填 -EINVAL (-22)，顺次向前回退读取。 */
		v_lo  = (s32)puc_rd_u32((const void *)(nh_a - 4));
		if (v_lo == -22)
			v_lo = (s32)puc_rd_u32((const void *)(nh_a - 8));
		if (v_lo == -22)
			v_lo = (s32)puc_rd_u32((const void *)(nh_a - 12));
		v_nh  = (s32)puc_rd_u32((const void *)nh_a);
		v_hi  = (s32)puc_rd_u32((const void *)hi_a);
		v_def = (s32)puc_rd_u32((const void *)def_a);
		/* 全机型/全协议统一写 495(49.5℃)，保留原厂 500/510/530 OVER_HIGH 过温强杀红线 */
		tgt = (v_hi > WARM_TARGET_TEMP) ? WARM_TARGET_TEMP : (v_hi - 5);

		/* 四重连续字段指纹校验（fail-closed）：
		 *  - normal_low_temp   ∈ [250, 420] (实机 350，兼容跳过 -22 未启用子温区)
		 *  - normal_high_temp  ∈ [400, 480] (实机 440, 允许 ±10 滞回)
		 *  - batt_over_high    ∈ [480, 560] (实机 500/510/530)
		 *  - default_nh_temp   ∈ [410, 470] (实机 440)
		 *  - 严格单调：v_lo < v_def < tgt < v_hi */
		if (v_lo < 250 || v_lo > 420 ||
		    v_nh < 400 || v_nh > 480 ||
		    v_hi < 480 || v_hi > 560 ||
		    v_def < 410 || v_def > 470 ||
		    !(v_lo < v_def && v_def < tgt && tgt < v_hi)) {
			return -1;
		}
		s->def_addr    = def_a;
		s->nh_addr     = nh_a;
		s->hi_addr     = hi_a;
		s->orig_def    = v_def;
		s->orig_nh     = v_nh;
		s->over_high   = v_hi;
		s->target_temp = tgt;
		s->captured    = true;
		*out_lo  = v_lo;
		*out_hi  = v_hi;
		*out_def = v_def;
		*out_tgt = tgt;
	} else {
		s32 cur_hi, cur_def, cur_nh;

		if (s->poisoned)
			return -3;
		/* 地址一致性校验（防异常指针漂移） */
		if (s->def_addr != def_a || s->nh_addr != nh_a || s->hi_addr != hi_a)
			return -2;
		/* 运行期二次值域金丝雀：确认只读邻域 over_high 未突变且 def/nh 仍在合法温区
		 * [300, 560] 的 orig±20 或 target±20 内，发现偏移漂移/堆复用立即自熔断停写。 */
		cur_hi  = (s32)puc_rd_u32((const void *)s->hi_addr);
		cur_def = (s32)puc_rd_u32((const void *)s->def_addr);
		cur_nh  = (s32)puc_rd_u32((const void *)s->nh_addr);
		if (cur_hi != s->over_high ||
		    cur_def < 300 || cur_def > 560 ||
		    cur_nh < 300 || cur_nh > 560 ||
		    (!warm_val_near(cur_def, s->orig_def) &&
		     !warm_val_near(cur_def, s->target_temp)) ||
		    (!warm_val_near(cur_nh, s->orig_def) &&
		     !warm_val_near(cur_nh, s->target_temp))) {
			s->poisoned = true;
			if (s->active) {
				enum acol_result result = warm_restore_slot_locked(s);

				if (result == ACOL_RESTORED)
					atomic_inc(&acol_restored);
				else if (result == ACOL_REPLACED)
					atomic_inc(&acol_replaced);
				else
					atomic_inc(&acol_skipped);
			}
			*out_lo  = cur_nh;
			*out_hi  = cur_hi;
			*out_def = cur_def;
			*out_tgt = s->target_temp;
			return -3;
		}
		*out_lo  = (s32)puc_rd_u32((const void *)(s->nh_addr - 4));
		*out_hi  = s->over_high;
		*out_def = s->orig_def;
		*out_tgt = s->target_temp;
	}

	if (!s->active) {
		WRITE_ONCE(*(s32 *)s->def_addr, s->target_temp);
		WRITE_ONCE(*(s32 *)s->nh_addr, s->target_temp);
		s->active = true;
		return 1;
	}
	/* 若内核在温区边界做了微调且仍开启 warm_hook，确保 default 保持目标值 */
	if ((s32)puc_rd_u32((const void *)s->def_addr) != s->target_temp)
		WRITE_ONCE(*(s32 *)s->def_addr, s->target_temp);
	return 0;
}

/* 恢复指定范围 [start, end) 的已激活协议槽位（调用方必须已持 warm_lock，临界区内禁止 printk） */
static void warm_restore_range_locked(int start, int end, int *restored, int *skipped)
{
	int i, done = 0, skip = 0;

	for (i = start; i < end && i < WARM_SLOT_NUM; i++) {
		struct warm_slot *s = &warm_slots[i];
		enum acol_result result;

		if (!s->captured || !s->active)
			continue;
		result = warm_restore_slot_locked(s);
		if (result == ACOL_RESTORED)
			done++;
		else if (result == ACOL_REPLACED)
			atomic_inc(&acol_replaced);
		else
			skip++;
	}
	atomic_add(done, &acol_restored);
	atomic_add(skip, &acol_skipped);
	*restored = done;
	*skipped = skip;
}

static void warm_restore_all_locked(int *restored, int *skipped)
{
	warm_restore_range_locked(0, WARM_SLOT_NUM, restored, skipped);
}

static void warm_restore_log(int done, int skip)
{
	if (skip)
		pr_warn("acol_charge: warm restore skipped %d slot(s) (value changed)\n", skip);
	if (done)
		pr_info("acol_charge: warm threshold restored (%d slot(s))\n", done);
}

static void warm_restore_all(void)
{
	int done = 0, skip = 0;
	unsigned long flags;

	warm_lock(&flags);
	warm_restore_all_locked(&done, &skip);
	warm_unlock(flags);
	warm_restore_log(done, skip);
}

static void warm_handle_gated(int slot_idx, unsigned long base, int nh_off, int def_off,
			      int hi_off, const int *gate_var)
{
	struct warm_slot *s = &warm_slots[slot_idx];
	unsigned long def_a, nh_a, hi_a, flags;
	s32 v_lo = 0, v_hi = 0, v_def = 0, v_tgt = WARM_TARGET_TEMP;
	int rc = 0;

	if (!READ_ONCE(*gate_var) || !kaddr_valid(base) || (base & 7))
		return;
	if (READ_ONCE(s->poisoned))
		return;

	atomic_inc(&warm_calls);

	def_a = base + (unsigned long)def_off;
	nh_a  = base + (unsigned long)nh_off;
	hi_a  = base + (unsigned long)hi_off;
	if (!kaddr_valid(def_a) || (def_a & 3) ||
	    !kaddr_valid(nh_a) || (nh_a & 3) ||
	    !kaddr_valid(hi_a) || (hi_a & 3)) {
		atomic_inc(&warm_skipped);
		return;
	}

	/* 热路径免锁快速短路：已捕获且激活、地址一致、default == target_temp 且 over_high 未突变；
	 * 若内核改写 default_nh_temp 或邻域 over_high 异常漂移，则穿透进锁内执行自愈或金丝雀熔断。 */
	if (READ_ONCE(s->active) && READ_ONCE(s->captured)) {
		unsigned long cap_def = READ_ONCE(s->def_addr);
		unsigned long cap_hi  = READ_ONCE(s->hi_addr);
		s32 cap_tgt = READ_ONCE(s->target_temp);

		if (cap_def == def_a && READ_ONCE(s->nh_addr) == nh_a &&
		    cap_hi == hi_a &&
		    (s32)puc_rd_u32((const void *)cap_def) == cap_tgt &&
		    warm_val_near(READ_ONCE(*(s32 *)nh_a), cap_tgt) &&
		    (s32)puc_rd_u32((const void *)cap_hi) == READ_ONCE(s->over_high))
			return;
	}

	warm_lock(&flags);
	if (READ_ONCE(*gate_var))
		rc = warm_apply_slot_locked(s, def_a, nh_a, hi_a, &v_lo, &v_hi, &v_def, &v_tgt);
	warm_unlock(flags);

	if (rc > 0) {
		atomic_inc(&warm_patched);
		pr_info("acol_charge: warm %s patched %d -> %d (lo=%d hi=%d def=%px nh=%px)\n",
			s->tag, v_def, v_tgt, v_lo, v_hi,
			(void *)def_a, (void *)nh_a);
	} else if (rc == -3) {
		atomic_inc(&warm_skipped);
		if (!READ_ONCE(s->canary_logged)) {
			WRITE_ONCE(s->canary_logged, true);
			pr_warn("acol_charge: warm %s canary tripped (def=%d nh=%d hi=%d exp_orig=%d exp_tgt=%d exp_hi=%d) -> disabled\n",
				s->tag, v_def, v_lo, v_hi,
				READ_ONCE(s->orig_def), v_tgt, READ_ONCE(s->over_high));
		}
	} else if (rc < 0) {
		atomic_inc(&warm_skipped);
		if (READ_ONCE(warm_debug))
			pr_warn("acol_charge: warm %s fingerprint skip rc=%d\n", s->tag, rc);
	}
}

static void warm_handle(int slot_idx, unsigned long base, int nh_off, int def_off)
{
	warm_handle_gated(slot_idx, base, nh_off, def_off, nh_off + 4, &warm_hook);
}

static int warm_ufcs_mon_pre(struct kprobe *kp, struct pt_regs *regs)
{
	warm_handle(WARM_SLOT_UFCS, (unsigned long)regs->regs[0], g_ufcs_mon_nh, g_ufcs_mon_def);
	return 0;
}

static int warm_ufcs_gw_pre(struct kprobe *kp, struct pt_regs *regs)
{
	warm_handle(WARM_SLOT_UFCS, (unsigned long)regs->regs[0], g_ufcs_gw_nh, g_ufcs_gw_def);
	return 0;
}

static void pps_ibat_handle(unsigned long base);

static int warm_pps_mon_pre(struct kprobe *kp, struct pt_regs *regs)
{
	unsigned long base = (unsigned long)regs->regs[0];

	if (READ_ONCE(warm_pps_on_monitor_work))
		pps_ibat_handle(base);
	warm_handle(WARM_SLOT_PPS, base, g_pps_mon_nh, g_pps_mon_def);
	return 0;
}

static int warm_pps_ac_pre(struct kprobe *kp, struct pt_regs *regs)
{
	warm_handle(WARM_SLOT_PPS, (unsigned long)regs->regs[0], g_pps_ac_nh, g_pps_ac_def);
	return 0;
}

static struct kprobe warm_ufcs_mon_kp = {
	.symbol_name = "oplus_ufcs_monitor_work",
	.pre_handler = warm_ufcs_mon_pre,
};
static struct kprobe warm_ufcs_gw_kp = {
	.symbol_name = "oplus_ufcs_gauge_update_work",
	.pre_handler = warm_ufcs_gw_pre,
};
static struct kprobe warm_pps_mon_kp = {
	.symbol_name = "oplus_pps_monitor_work",
	.pre_handler = warm_pps_mon_pre,
};
static struct kprobe warm_pps_ac_kp = {
	.symbol_name = "oplus_pps_charge_allow_check",
	.pre_handler = warm_pps_ac_pre,
};

/* 通用温区开关切换：对 [start, end) 槽位执行原子重应用或恢复（UFCS/PPS 与 SVOOC 共用） */
static int warm_hook_set_range(const char *val, int *gate, int start, int end)
{
	int v = 0, ret = kstrtoint(val, 0, &v);
	int i, done = 0, skip = 0, reapplied = 0;
	bool reapplied_slot[WARM_SLOT_NUM] = { false };
	s32 reapplied_tgt[WARM_SLOT_NUM] = { 0 };
	unsigned long flags;

	if (ret)
		return ret;
	if (v) {
		warm_lock(&flags);
		WRITE_ONCE(*gate, 1);
		for (i = start; i < end; i++) {
			struct warm_slot *s = &warm_slots[i];

			if (s->captured && !s->active && !s->poisoned) {
				s32 cur_def = (s32)puc_rd_u32((const void *)s->def_addr);

				if (cur_def == s->orig_def &&
				    READ_ONCE(*(s32 *)s->hi_addr) == s->over_high &&
				    READ_ONCE(*(s32 *)s->nh_addr) == s->orig_nh) {
					WRITE_ONCE(*(s32 *)s->def_addr, s->target_temp);
					WRITE_ONCE(*(s32 *)s->nh_addr, s->target_temp);
					s->active = true;
					reapplied_slot[i] = true;
					reapplied_tgt[i] = s->target_temp;
					reapplied++;
				}
			}
		}
		warm_unlock(flags);
		if (reapplied) {
			atomic_add(reapplied, &warm_patched);
			for (i = start; i < end; i++) {
				if (reapplied_slot[i])
					pr_info("acol_charge: warm %s re-applied -> %d\n",
						warm_slots[i].tag, reapplied_tgt[i]);
			}
		}
	} else {
		warm_lock(&flags);
		WRITE_ONCE(*gate, 0);
		warm_restore_range_locked(start, end, &done, &skip);
		warm_unlock(flags);
		warm_restore_log(done, skip);
	}
	return 0;
}

static int warm_hook_set(const char *val, const struct kernel_param *kp)
{
	return warm_hook_set_range(val, &warm_hook, 0, WARM_SLOT_VOOC);
}

static int warm_hook_get(char *buf, const struct kernel_param *kp)
{
	int n = int_str(buf, READ_ONCE(warm_hook));

	buf[n++] = '\n';
	return n;
}

static int warm_stat_get(char *buf, const struct kernel_param *kp)
{
	int n = 0;
	int u_ok = (warm_ufcs_mon_ok || warm_ufcs_gw_ok) ? 1 : 0;
	int p_ok = (warm_pps_mon_ok || warm_pps_ac_ok) ? 1 : 0;
	bool u_cap = READ_ONCE(warm_slots[WARM_SLOT_UFCS].captured);
	bool p_cap = READ_ONCE(warm_slots[WARM_SLOT_PPS].captured);

	/* 格式（15列，向后兼容前11列）：
	 * u_ok u_cap u_act u_orig p_ok p_cap p_act p_orig calls patched skipped u_tgt u_hi p_tgt p_hi */
	n += int_str(buf + n, u_ok);
	buf[n++] = ' ';
	n += int_str(buf + n, u_cap ? 1 : 0);
	buf[n++] = ' ';
	n += int_str(buf + n, READ_ONCE(warm_slots[WARM_SLOT_UFCS].active) ? 1 : 0);
	buf[n++] = ' ';
	n += int_str(buf + n, READ_ONCE(warm_slots[WARM_SLOT_UFCS].orig_def));
	buf[n++] = ' ';
	n += int_str(buf + n, p_ok);
	buf[n++] = ' ';
	n += int_str(buf + n, p_cap ? 1 : 0);
	buf[n++] = ' ';
	n += int_str(buf + n, READ_ONCE(warm_slots[WARM_SLOT_PPS].active) ? 1 : 0);
	buf[n++] = ' ';
	n += int_str(buf + n, READ_ONCE(warm_slots[WARM_SLOT_PPS].orig_def));
	buf[n++] = ' ';
	n += int_str(buf + n, atomic_read(&warm_calls));
	buf[n++] = ' ';
	n += int_str(buf + n, atomic_read(&warm_patched));
	buf[n++] = ' ';
	n += int_str(buf + n, atomic_read(&warm_skipped));
	buf[n++] = ' ';
	n += int_str(buf + n, u_cap ? READ_ONCE(warm_slots[WARM_SLOT_UFCS].target_temp) : 0);
	buf[n++] = ' ';
	n += int_str(buf + n, u_cap ? READ_ONCE(warm_slots[WARM_SLOT_UFCS].over_high) : 0);
	buf[n++] = ' ';
	n += int_str(buf + n, p_cap ? READ_ONCE(warm_slots[WARM_SLOT_PPS].target_temp) : 0);
	buf[n++] = ' ';
	n += int_str(buf + n, p_cap ? READ_ONCE(warm_slots[WARM_SLOT_PPS].over_high) : 0);
	buf[n++] = '\n';
	return n;
}

static const struct kernel_param_ops warm_stat_ops = { .get = warm_stat_get };
module_param_cb(warm_stat, &warm_stat_ops, NULL, 0444);

/* 优先使用模块限定前缀（oplus_chg_v2:sym）防同名 LOCAL 符号撞车，失败时回退无前缀 */
static int cv_register_kprobe_mod(struct kprobe *kp, const char *mod_sym, const char *plain_sym)
{
	/* Never resolve a bare vote() or a similarly named implementation in another module. */
	kp->addr = NULL;
	kp->symbol_name = mod_sym;
	return register_kprobe(kp);
}

/* 通过临时 kprobe 取符号地址（不依赖未导出 kallsyms_lookup_name） */
static unsigned long warm_sym_addr_mod(const char *mod_sym, const char *plain_sym)
{
	struct kprobe probe = { 0 };
	unsigned long a;

	if (cv_register_kprobe_mod(&probe, mod_sym, plain_sym))
		return 0;
	a = (unsigned long)probe.addr;
	unregister_kprobe(&probe);
	if (!kaddr_valid(a) || (a & 3))
		return 0;
	return a;
}

static void warm_init_hooks(void)
{
	unsigned long fn_mon, fn_norm, fn_aux;
	int delta, chip_nh = 0, chip_def = 0, woff = 0;

	if (acol_proto == 15) {
		/* ---- UFCS ---- */
		fn_mon = warm_sym_addr_mod("oplus_chg_v2:oplus_ufcs_monitor_work",
					   "oplus_ufcs_monitor_work");
		if (fn_mon && warm_scan_monitor_work(fn_mon, &g_ufcs_mon_nh, &g_ufcs_mon_def)) {
			delta = g_ufcs_mon_nh - g_ufcs_mon_def;
			if (cv_register_kprobe_mod(&warm_ufcs_mon_kp,
						   "oplus_chg_v2:oplus_ufcs_monitor_work",
						   "oplus_ufcs_monitor_work") == 0) {
				warm_ufcs_mon_ok = true;
				pr_info("acol_charge: warm ufcs_mon @ %px (nh=%#x def=%#x delta=%#x)\n",
					warm_ufcs_mon_kp.addr, g_ufcs_mon_nh, g_ufcs_mon_def, delta);
			}
			fn_aux = warm_sym_addr_mod("oplus_chg_v2:oplus_ufcs_gauge_update_work",
						   "oplus_ufcs_gauge_update_work");
			if (fn_aux && warm_scan_sub10(fn_aux, &g_ufcs_gw_nh) && g_ufcs_gw_nh > delta) {
				g_ufcs_gw_def = g_ufcs_gw_nh - delta;
				if (cv_register_kprobe_mod(&warm_ufcs_gw_kp,
							   "oplus_chg_v2:oplus_ufcs_gauge_update_work",
							   "oplus_ufcs_gauge_update_work") == 0) {
					warm_ufcs_gw_ok = true;
					pr_info("acol_charge: warm ufcs_gw  @ %px (nh=%#x def=%#x)\n",
						warm_ufcs_gw_kp.addr, g_ufcs_gw_nh, g_ufcs_gw_def);
				}
			}
		} else {
			/* ColorOS 17.0.2.30x+ 回退路径：先扫 set_current_temp_normal_range，再兜底 init+reset */
			unsigned long fn_init, fn_rst;
			bool ok30 = false;

			fn_norm = warm_sym_addr_mod("oplus_chg_v2:oplus_ufcs_set_current_temp_normal_range",
						    "oplus_ufcs_set_current_temp_normal_range");
			if (fn_norm && warm_scan_normal_range(fn_norm, &chip_nh, &chip_def)) {
				ok30 = true;
			} else {
				fn_init = warm_sym_addr_mod("oplus_chg_v2:oplus_ufcs_init_normal_high_temp_range",
							    "oplus_ufcs_init_normal_high_temp_range");
				fn_rst  = warm_sym_addr_mod("oplus_chg_v2:oplus_ufcs_reset_temp_range",
							    "oplus_ufcs_reset_temp_range");
				ok30 = warm_scan_init_and_reset(fn_init, fn_rst, &chip_nh, &chip_def);
			}
			if (ok30) {
				delta = chip_nh - chip_def;
				if (fn_mon && warm_scan_work_off(fn_mon, &woff) &&
				    chip_nh > woff && chip_def > woff) {
					g_ufcs_mon_nh  = chip_nh - woff;
					g_ufcs_mon_def = chip_def - woff;
					if (cv_register_kprobe_mod(&warm_ufcs_mon_kp,
								   "oplus_chg_v2:oplus_ufcs_monitor_work",
								   "oplus_ufcs_monitor_work") == 0) {
						warm_ufcs_mon_ok = true;
						pr_info("acol_charge: warm ufcs_mon(30x) @ %px (nh=%#x def=%#x woff=%#x delta=%#x)\n",
							warm_ufcs_mon_kp.addr, g_ufcs_mon_nh, g_ufcs_mon_def, woff, delta);
					}
				} else {
					g_ufcs_mon_nh  = chip_nh;
					g_ufcs_mon_def = chip_def;
					if (cv_register_kprobe_mod(&warm_ufcs_mon_kp,
								   "oplus_chg_v2:oplus_ufcs_set_current_temp_normal_range",
								   "oplus_ufcs_set_current_temp_normal_range") == 0) {
						warm_ufcs_mon_ok = true;
						pr_info("acol_charge: warm ufcs_norm(30x) @ %px (nh=%#x def=%#x delta=%#x)\n",
							warm_ufcs_mon_kp.addr, g_ufcs_mon_nh, g_ufcs_mon_def, delta);
					}
				}
				fn_aux = warm_sym_addr_mod("oplus_chg_v2:oplus_ufcs_gauge_update_work",
							   "oplus_ufcs_gauge_update_work");
				if (fn_aux && warm_scan_sub10(fn_aux, &g_ufcs_gw_nh) && g_ufcs_gw_nh > delta) {
					g_ufcs_gw_def = g_ufcs_gw_nh - delta;
					if (cv_register_kprobe_mod(&warm_ufcs_gw_kp,
								   "oplus_chg_v2:oplus_ufcs_gauge_update_work",
								   "oplus_ufcs_gauge_update_work") == 0) {
						warm_ufcs_gw_ok = true;
						pr_info("acol_charge: warm ufcs_gw(30x) @ %px (nh=%#x def=%#x)\n",
							warm_ufcs_gw_kp.addr, g_ufcs_gw_nh, g_ufcs_gw_def);
					}
				}
			} else {
				pr_warn("acol_charge: warm ufcs 跨版本指纹未匹配，跳过 UFCS WARM 钩子\n");
			}
		}
	} else {
		/* ---- PPS ---- */
		fn_mon = warm_sym_addr_mod("oplus_chg_v2:oplus_pps_monitor_work",
					   "oplus_pps_monitor_work");
		if (fn_mon && warm_scan_monitor_work(fn_mon, &g_pps_mon_nh, &g_pps_mon_def)) {
			delta = g_pps_mon_nh - g_pps_mon_def;
			if (cv_register_kprobe_mod(&warm_pps_mon_kp,
						   "oplus_chg_v2:oplus_pps_monitor_work",
						   "oplus_pps_monitor_work") == 0) {
				warm_pps_mon_ok = true;
				warm_pps_on_monitor_work = true;
				pr_info("acol_charge: warm pps_mon  @ %px (nh=%#x def=%#x delta=%#x)\n",
					warm_pps_mon_kp.addr, g_pps_mon_nh, g_pps_mon_def, delta);
			}
			fn_aux = warm_sym_addr_mod("oplus_chg_v2:oplus_pps_charge_allow_check",
						   "oplus_pps_charge_allow_check");
			if (fn_aux && warm_scan_sub10(fn_aux, &g_pps_ac_nh) && g_pps_ac_nh > delta) {
				g_pps_ac_def = g_pps_ac_nh - delta;
				if (cv_register_kprobe_mod(&warm_pps_ac_kp,
							   "oplus_chg_v2:oplus_pps_charge_allow_check",
							   "oplus_pps_charge_allow_check") == 0) {
					warm_pps_ac_ok = true;
					pr_info("acol_charge: warm pps_ac   @ %px (nh=%#x def=%#x)\n",
						warm_pps_ac_kp.addr, g_pps_ac_nh, g_pps_ac_def);
				}
			}
		} else {
			/* ColorOS 17.0.2.30x+ 回退路径：normal_range 与 charge_allow_check 均直接以 x0 = chip 传参；
			 * 若能从周期运行的 oplus_pps_monitor_work 反解出 work 偏移，优先迁移到 monitor_work
			 * （与 UFCS 30x 路径一致，否则 set_current_temp_normal_range 仅温区切换时才触发）。 */
			unsigned long fn_init, fn_rst;
			bool ok30 = false;

			fn_norm = warm_sym_addr_mod("oplus_chg_v2:oplus_pps_set_current_temp_normal_range",
						    "oplus_pps_set_current_temp_normal_range");
			if (fn_norm && warm_scan_normal_range(fn_norm, &chip_nh, &chip_def)) {
				ok30 = true;
			} else {
				fn_init = warm_sym_addr_mod("oplus_chg_v2:oplus_pps_init_normal_high_temp_range",
							    "oplus_pps_init_normal_high_temp_range");
				fn_rst  = warm_sym_addr_mod("oplus_chg_v2:oplus_pps_reset_temp_range",
							    "oplus_pps_reset_temp_range");
				ok30 = warm_scan_init_and_reset(fn_init, fn_rst, &chip_nh, &chip_def);
			}
			if (ok30) {
				delta = chip_nh - chip_def;
				if (fn_mon && warm_scan_work_off(fn_mon, &woff) &&
				    chip_nh > woff && chip_def > woff) {
					g_pps_mon_nh  = chip_nh - woff;
					g_pps_mon_def = chip_def - woff;
					if (cv_register_kprobe_mod(&warm_pps_mon_kp,
								   "oplus_chg_v2:oplus_pps_monitor_work",
								   "oplus_pps_monitor_work") == 0) {
						warm_pps_mon_ok = true;
						warm_pps_on_monitor_work = true;
						pr_info("acol_charge: warm pps_mon(30x) @ %px (nh=%#x def=%#x woff=%#x delta=%#x)\n",
							warm_pps_mon_kp.addr, g_pps_mon_nh, g_pps_mon_def,
							woff, delta);
					}
				} else {
					g_pps_mon_nh  = chip_nh;
					g_pps_mon_def = chip_def;
					if (cv_register_kprobe_mod(&warm_pps_mon_kp,
								   "oplus_chg_v2:oplus_pps_set_current_temp_normal_range",
								   "oplus_pps_set_current_temp_normal_range") == 0) {
						warm_pps_mon_ok = true;
						pr_info("acol_charge: warm pps_norm(30x) @ %px (nh=%#x def=%#x delta=%#x)\n",
							warm_pps_mon_kp.addr, g_pps_mon_nh, g_pps_mon_def, delta);
					}
				}
				g_pps_ac_nh  = chip_nh;
				g_pps_ac_def = chip_def;
				if (cv_register_kprobe_mod(&warm_pps_ac_kp,
							   "oplus_chg_v2:oplus_pps_charge_allow_check",
							   "oplus_pps_charge_allow_check") == 0) {
					warm_pps_ac_ok = true;
					pr_info("acol_charge: warm pps_ac(30x) @ %px (nh=%#x def=%#x)\n",
						warm_pps_ac_kp.addr, g_pps_ac_nh, g_pps_ac_def);
				}
			} else {
				pr_warn("acol_charge: warm pps 跨版本指纹未匹配，跳过 PPS WARM 钩子\n");
			}
		}
	}
}

/* ============================================================================
 * 钩子 D：UFCS ADSP ufcs_power_ready 超时死锁自愈（pdo_hook，跨 C15~C17 零硬编码）
 *
 * 跨版本静态指纹（C15.126 ~ C17.101 + 实机共 8/8 验证零歧义）：
 *   1) 函数内唯一一组连续双指令：mov w0, wzr (0x2A1F03E0) ; strb wzr, [xRn, #imm12]
 *      -> 直接解析出 ready 基址寄存器 ready_rn（C15: x19, C16~C17: x24）与 ready_imm；
 *   2) 函数内唯一一条 mov w0, #-1 (0x12800000) -> 超时/失败返回点 err_off（C15: +0x228, C16~C17: +0x1c8），
 *      且该指令为纯立即数 ALU 指令，kprobe 单步最安全，此时 x19/x24 均为 callee-saved 且仍有效；
 *   3) 唯一等待循环指纹：
 *      [可选 -6/-5: ldrb wR, [xReadyRn, #exit_imm] ; cbnz wR]（C16~C17 为 +7，C15 无此字段）
 *      -4/-3: ldrb wR, [xReadyRn, #ready_imm] ; cbnz wR（与步骤 1 交叉校验完全一致）
 *      -2/-1: ldr  wR, [xOnlineRn, #online_off] ; cbz wR（解析 bcdev->usb_online 偏移）
 *       0   : mov  w0, #0x14 (0x52800280，msleep(20))
 * ==========================================================================*/
#define PDO_SCAN_MAX_INSNS    768
#define A64_MOV_W0_WZR        0x2A1F03E0u
#define A64_MOV_W0_NEG1       0x12800000u
#define A64_MOV_W0_20         0x52800280u

static bool pdo_hook;

static bool pdo_debug;

static bool pdo_kp_ok;
static int g_pdo_err_off;
static int g_pdo_ready_rn;
static int g_pdo_ready_imm;
static int g_pdo_online_rn;
static int g_pdo_online_off;
static bool g_pdo_has_exit;
static int g_pdo_exit_imm;

static atomic_t pdo_hits      = ATOMIC_INIT(0);
static atomic_t pdo_recovered = ATOMIC_INIT(0);
static atomic_t pdo_skipped   = ATOMIC_INIT(0);

static inline bool a64_is_ldrb_uimm(u32 w)     { return (w & 0xFFC00000u) == 0x39400000u; }
static inline bool a64_is_ldrh_uimm(u32 w)     { return (w & 0xFFC00000u) == 0x79400000u; }
static inline bool a64_is_ldurh(u32 w)         { return (w & 0xFFE00C00u) == 0x78400000u; }
static inline int  a64_imm9_s(u32 w)
{
	int v = (int)((w >> 12) & 0x1FFu);

	return (v & 0x100) ? (v - 512) : v;
}
static inline bool a64_is_bhi(u32 w)           { return (w & 0xFF00001Fu) == 0x54000008u; }
static inline bool a64_is_strb_wzr_uimm(u32 w) { return (w & 0xFFC0001Fu) == 0x3900001Fu; }
static inline bool a64_is_cbz_w(u32 w)         { return (w & 0xFF000000u) == 0x34000000u; }
static inline bool a64_is_cbnz_w(u32 w)        { return (w & 0xFF000000u) == 0x35000000u; }
static inline bool a64_is_tbnz_bit0(u32 w)     { return (w & 0xFFF80000u) == 0x37000000u; }
static inline bool a64_is_cmp_w_1(u32 w)       { return (w & 0xFFFFFC1Fu) == 0x7100041Fu; }
static inline bool a64_is_beq(u32 w)           { return (w & 0xFF00001Fu) == 0x54000000u; }

static bool pdo_scan_adsp_ufcs_pdo_set(unsigned long fn)
{
	int n_insns = warm_fn_insns(fn, PDO_SCAN_MAX_INSNS);
	int strb_cnt = 0, err_cnt = 0, loop_cnt = 0;
	int ready_rn = -1, ready_imm = -1;
	int online_rn = -1, online_off = -1;
	int err_offs[4];
	int err_off = -1, loop_pos = -1;
	bool has_exit = false;
	int exit_imm = -1;
	int i;

	if (n_insns < 64)
		return false;

	for (i = 0; i < n_insns; i++) {
		u32 w = cv_rd32(fn + (unsigned long)i * 4);

		if (i >= 1 && cv_rd32(fn + (unsigned long)(i - 1) * 4) == A64_MOV_W0_WZR &&
		    a64_is_strb_wzr_uimm(w)) {
			ready_rn = (int)a64_rn(w);
			ready_imm = (int)a64_imm12(w);
			strb_cnt++;
		}
		if (w == A64_MOV_W0_NEG1) {
			if (err_cnt < 4)
				err_offs[err_cnt] = i * 4;
			err_cnt++;
		}
	}

	if (strb_cnt != 1 || err_cnt < 1 || err_cnt > 2 || ready_rn < 19 || ready_rn > 28)
		return false;

	for (i = 4; i < n_insns; i++) {
		u32 w = cv_rd32(fn + (unsigned long)i * 4);
		u32 w_cbz, w_ldr;
		int cand_orn, cand_ooff;
		bool matched = false;
		bool cand_has_exit = false;
		int cand_exit_imm = -1;

		if (w != A64_MOV_W0_20)
			continue;
		w_cbz = cv_rd32(fn + (unsigned long)(i - 1) * 4);
		w_ldr = cv_rd32(fn + (unsigned long)(i - 2) * 4);

		if (!a64_is_cbz_w(w_cbz) || !a64_is_ldr_w(w_ldr) ||
		    a64_rd(w_cbz) != a64_rd(w_ldr))
			continue;
		cand_orn = (int)a64_rn(w_ldr);
		cand_ooff = (int)(a64_imm12(w_ldr) * 4);
		if (cand_orn < 19 || cand_orn > 28 || cand_ooff < 0x100)
			continue;

		/* 形态 A（Linux 6.1 / 6.6）：-4 ldrb [xReadyRn,#ready_imm]; -3 cbnz wR */
		{
			u32 w_rcbnz = cv_rd32(fn + (unsigned long)(i - 3) * 4);
			u32 w_rldrb = cv_rd32(fn + (unsigned long)(i - 4) * 4);

			if (a64_is_cbnz_w(w_rcbnz) && a64_is_ldrb_uimm(w_rldrb) &&
			    a64_rd(w_rcbnz) == a64_rd(w_rldrb) &&
			    (int)a64_rn(w_rldrb) == ready_rn &&
			    (int)a64_imm12(w_rldrb) == ready_imm) {
				matched = true;
				if (i >= 6) {
					u32 w_ecbnz = cv_rd32(fn + (unsigned long)(i - 5) * 4);
					u32 w_eldrb = cv_rd32(fn + (unsigned long)(i - 6) * 4);

					if ((a64_is_cbnz_w(w_ecbnz) || a64_is_tbnz_bit0(w_ecbnz)) &&
					    a64_is_ldrb_uimm(w_eldrb) &&
					    a64_rd(w_ecbnz) == a64_rd(w_eldrb) &&
					    (int)a64_rn(w_eldrb) == ready_rn) {
						int ex = (int)a64_imm12(w_eldrb);

						if (ex > ready_imm && ex - ready_imm <= 16) {
							cand_has_exit = true;
							cand_exit_imm = ex;
						}
					}
				}
			}
		}

		/* 形态 B（Linux 6.12 / 6.18）：-5 ldrb [xReadyRn,#ready_imm]; -4 cmp wR,#1; -3 b.eq */
		if (!matched && i >= 5) {
			u32 w_beq   = cv_rd32(fn + (unsigned long)(i - 3) * 4);
			u32 w_cmp   = cv_rd32(fn + (unsigned long)(i - 4) * 4);
			u32 w_rldrb = cv_rd32(fn + (unsigned long)(i - 5) * 4);

			if (a64_is_beq(w_beq) && a64_is_cmp_w_1(w_cmp) &&
			    a64_is_ldrb_uimm(w_rldrb) &&
			    a64_rn(w_cmp) == a64_rd(w_rldrb) &&
			    (int)a64_rn(w_rldrb) == ready_rn &&
			    (int)a64_imm12(w_rldrb) == ready_imm) {
				matched = true;
				if (i >= 7) {
					u32 w_ebr   = cv_rd32(fn + (unsigned long)(i - 6) * 4);
					u32 w_eldrb = cv_rd32(fn + (unsigned long)(i - 7) * 4);

					if ((a64_is_tbnz_bit0(w_ebr) || a64_is_cbnz_w(w_ebr)) &&
					    a64_is_ldrb_uimm(w_eldrb) &&
					    a64_rd(w_ebr) == a64_rd(w_eldrb) &&
					    (int)a64_rn(w_eldrb) == ready_rn) {
						int ex = (int)a64_imm12(w_eldrb);

						if (ex > ready_imm && ex - ready_imm <= 16) {
							cand_has_exit = true;
							cand_exit_imm = ex;
						}
					}
				}
			}
		}

		if (!matched)
			continue;

		online_rn  = cand_orn;
		online_off = cand_ooff;
		has_exit   = cand_has_exit;
		exit_imm   = cand_exit_imm;
		loop_pos   = i * 4;
		loop_cnt++;
	}

	if (loop_cnt != 1)
		return false;

	if (err_cnt == 1) {
		err_off = err_offs[0];
	} else {
		/* 新版 oplus_hal_adsp.c 存在两处 return -1（写属性失败 / 等待超时）：
		 * 优先选取位于 msleep(20) 等待循环之后的超时返回点。 */
		for (i = err_cnt - 1; i >= 0; i--) {
			if (err_offs[i] > loop_pos) {
				err_off = err_offs[i];
				break;
			}
		}
		if (err_off <= 0)
			err_off = err_offs[err_cnt - 1];
	}
	if (err_off <= 0)
		return false;

	g_pdo_err_off    = err_off;
	g_pdo_ready_rn   = ready_rn;
	g_pdo_ready_imm  = ready_imm;
	g_pdo_online_rn  = online_rn;
	g_pdo_online_off = online_off;
	g_pdo_has_exit   = has_exit;
	g_pdo_exit_imm   = exit_imm;
	return true;
}

static int pdo_err_pre(struct kprobe *kp, struct pt_regs *regs)
{
	unsigned long ready_base, online_base, ready_addr, online_addr, exit_addr;
	u32 online_val = 0;
	u8 ready_val = 1, exit_val = 0;
	int rec;

	if (!READ_ONCE(pdo_hook))
		return 0;

	atomic_inc(&pdo_hits);

	ready_base  = (unsigned long)regs->regs[g_pdo_ready_rn];
	online_base = (unsigned long)regs->regs[g_pdo_online_rn];
	if (!kaddr_valid(ready_base) || !kaddr_valid(online_base) || (online_base & 3)) {
		atomic_inc(&pdo_skipped);
		return 0;
	}

	ready_addr  = ready_base + (unsigned long)g_pdo_ready_imm;
	online_addr = online_base + (unsigned long)g_pdo_online_off;
	if (!kaddr_valid(ready_addr) || !kaddr_valid(online_addr) || (online_addr & 3)) {
		atomic_inc(&pdo_skipped);
		return 0;
	}

	/* 仅在 USB 在线时恢复，绝不干扰拔线退出路径 */
	online_val = puc_rd_u32((const void *)online_addr);
	if (online_val == 0) {
		atomic_inc(&pdo_skipped);
		return 0;
	}

	/* 仅在 ufcs_power_ready 确为 0 时恢复（排除 battery_chg_write 失败路径，此时 ready==1）*/
	puc_rd(&ready_val, (const void *)ready_addr, 1);
	if (ready_val != 0) {
		atomic_inc(&pdo_skipped);
		return 0;
	}

	/* C16~C17：若已置 ufcs_exit_flag，绝不干扰正常退出 UFCS */
	if (g_pdo_has_exit) {
		exit_addr = ready_base + (unsigned long)g_pdo_exit_imm;
		if (!kaddr_valid(exit_addr)) {
			atomic_inc(&pdo_skipped);
			return 0;
		}
		puc_rd(&exit_val, (const void *)exit_addr, 1);
		if (exit_val != 0) {
			atomic_inc(&pdo_skipped);
			return 0;
		}
	}

	WRITE_ONCE(*(u8 *)ready_addr, 1);
	rec = atomic_inc_return(&pdo_recovered);
	if (rec <= 10 || (rec % 10) == 0 || READ_ONCE(pdo_debug))
		pr_info("acol_charge: ufcs_power_ready timeout recovered (#%d, online=%u)\n",
			rec, online_val);
	return 0;
}

static struct kprobe pdo_err_kp = {
	.pre_handler = pdo_err_pre,
};

static int pdo_stat_get(char *buf, const struct kernel_param *kp)
{
	int n = 0;

	/* 格式：ok err_off ready_rn ready_imm online_off has_exit hits recovered skipped */
	n += int_str(buf + n, pdo_kp_ok ? 1 : 0);
	buf[n++] = ' ';
	n += int_str(buf + n, g_pdo_err_off);
	buf[n++] = ' ';
	n += int_str(buf + n, g_pdo_ready_rn);
	buf[n++] = ' ';
	n += int_str(buf + n, g_pdo_ready_imm);
	buf[n++] = ' ';
	n += int_str(buf + n, g_pdo_online_off);
	buf[n++] = ' ';
	n += int_str(buf + n, g_pdo_has_exit ? 1 : 0);
	buf[n++] = ' ';
	n += int_str(buf + n, atomic_read(&pdo_hits));
	buf[n++] = ' ';
	n += int_str(buf + n, atomic_read(&pdo_recovered));
	buf[n++] = ' ';
	n += int_str(buf + n, atomic_read(&pdo_skipped));
	buf[n++] = '\n';
	return n;
}

static const struct kernel_param_ops pdo_stat_ops = { .get = pdo_stat_get };
module_param_cb(pdo_stat, &pdo_stat_ops, NULL, 0444);

static void pdo_init_hook(void)
{
	unsigned long fn = warm_sym_addr_mod("oplus_chg_v2:oplus_chg_adsp_ufcs_pdo_set",
					     "oplus_chg_adsp_ufcs_pdo_set");
	int ret;

	if (!fn || !pdo_scan_adsp_ufcs_pdo_set(fn)) {
		pr_warn("acol_charge: pdo 跨版本指纹未匹配，跳过 ufcs_power_ready 自愈钩子\n");
		return;
	}
	pdo_err_kp.symbol_name = NULL;
	pdo_err_kp.offset = 0;
	pdo_err_kp.addr = (kprobe_opcode_t *)(fn + (unsigned long)g_pdo_err_off);
	ret = register_kprobe(&pdo_err_kp);
	if (ret == 0) {
		if ((u32)pdo_err_kp.opcode != A64_MOV_W0_NEG1) {
			unregister_kprobe(&pdo_err_kp);
			pr_warn("acol_charge: pdo err opcode mismatch (%#x), unregistered\n",
				(u32)pdo_err_kp.opcode);
			return;
		}
		pdo_kp_ok = true;
		pr_info("acol_charge: pdo kprobe @ %px (+%#x, ready=x%d+%#x online=x%d+%#x exit=%d)\n",
			pdo_err_kp.addr, g_pdo_err_off,
			g_pdo_ready_rn, g_pdo_ready_imm,
			g_pdo_online_rn, g_pdo_online_off,
			g_pdo_has_exit ? g_pdo_exit_imm : -1);
	} else {
		pr_warn("acol_charge: register_kprobe(pdo) -> %d\n", ret);
	}
}

/* ============================================================================
 * 钩子 E：AP VOOCPHY SVOOC 100 mA 细调流、去阶梯、防提前满充退充与双层 WARM 温区解除
 *
 * 适用范围：搭载 AP 侧内核 VOOCPHY（oplus,voocphy_support = 2/3，覆盖 ColorOS 14–17 / Linux 6.1–6.18）。
 * 高通 ADSP VOOCPHY（voocphy_support = 1）运行期不调用 oplus_voocphy_set_fastchg_current，
 * ap_seen 恒为 0，AP 电流直控/满充/首帧解锁钩子天然零侵入；ADSP 机型仅由用户态 ADSP_VOOC_ASSIST
 * 协同启用 svooc_warm_hook (49.5℃) 与 VOOC_CURR 闭环温控。
 *
 * AP 控制字段（通过同一个 control 命令下发）：
 *   1) svooc_ibus_ma (0 或 300..12700 mA IBUS)：
 *      - 在 oplus_voocphy_set_fastchg_current 入口按动态解码偏移（兼容 C14/15 3-load、
 *        C16/17 4-load 与 C16.0.10.600 编译器提前加载 batt_spec_curr 的 5-load）
 *        写入 req = svooc_ibus_ma / 100 至 current_max / ap_curr 并按需清 full_limit / current_pcc；
 *      - 对 PCC 策略机型暂存并置 0 pcc_support（off_pcc - 3），避免函数尾部覆写 current_pcc；
 *      - 依赖内核原厂 vol_event_handle (500ms 无条件，C14–C17 全覆盖) 与 ibus_check (100ms) 自然派发，
 *        不篡改 hrtimer 内部定时槽；关闭/卸载时原子还原 current_max / ap_curr / pcc_support；
 *      - 保留 temp_curr（DTBO 峰值）、batt_spec_curr（并联均衡）及 LR 判定的从 CP 3A 故障锁存。
 *   2) svooc_init_cap_ma (0 或 300..12700 mA IBUS)：
 *      在 oplus_voocphy_set_txbuff 首帧 ASK_CURRENT_LEVEL(0x03) 解锁高 SOC 握手上限，
 *      并在紧随其后的首帧 GET_BATT_VOL(0x01) 置 adjust_curr=5 触发协议层 0x1f 确定性回落。
 *   3) svooc_full_hook (bool)：
 *      在 oplus_voocphy_set_status_and_notify_ap 将非 safe_event_handle 来源的 0x5a
 *      (FAST_NOTIFY_FULL) 改写为 0x58 (FAST_NOTIFY_ONGOING)，保留硬件超时、BTB 过温 (0x5d)、
 *      山寨头 (0x55)、过温 (0x59)、通信/IC 异常 (0x63/0x64)；同步协同 vote_pre 屏蔽
 *      VOOC_DISABLE / VOOC_NOT_ALLOW 上的满充投票。
 *   4) svooc_warm_hook (bool)：
 *      复用 WARM_SLOT_VOOC（oplus_vooc_check_temp_range / get_temp_range / is_allow_fast_chg）与
 *      WARM_SLOT_VPHY（oplus_voocphy_check_fastchg_real_allow + svooc_curr_pre 运行期协同捕获，
 *      兜底 C14 无 query_temp_range 与 C15–C17 冷插电首帧竞态），双层将 440 -> 495 (49.5℃)，
 *      关闭/卸载原子还原两槽。
 * ==========================================================================*/

static bool svooc_debug;

static atomic_t svooc_lockv        = ATOMIC_INIT(0);
static atomic_t svooc_ap_seen      = ATOMIC_INIT(0);
static atomic_t svooc_curr_patched = ATOMIC_INIT(0);

static int svooc_canary_get(char *buf, const struct kernel_param *kp)
{
	int n = int_str(buf, atomic_read(&svooc_poisoned));

	buf[n++] = '\n';
	return n;
}

static const struct kernel_param_ops svooc_canary_ops = { .get = svooc_canary_get };
module_param_cb(svooc_canary, &svooc_canary_ops, NULL, 0444);

static inline void svooc_lock(unsigned long *flags)  { cv_irq_lock(&svooc_lockv, flags); }
static inline void svooc_unlock(unsigned long flags) { cv_irq_unlock(&svooc_lockv, flags); }

/* 动态解码出的 struct oplus_voocphy_manager / oplus_vooc_chip 偏移 */
static int g_sv_off_expect, g_sv_off_max, g_sv_off_ap, g_sv_off_temp;
static int g_sv_off_fcl, g_sv_off_pcc, g_sv_off_pcc_en;
static int g_sv_off_adapter_type, g_sv_off_txbuff, g_sv_off_ask_cmd, g_sv_off_adjust_curr;
static int g_vooc_qtr_nh, g_vooc_qtr_def;
static int g_vphy_ra_nh, g_vphy_ra_hi;

static void svooc_canary_trip(const char *why, u32 cur_max, u32 cur_ap,
			      u32 cur_temp, u8 pcc_en, u32 cur_fcl, u32 cur_pcc)
{
	if (atomic_xchg(&svooc_poisoned, 1) == 0)
		pr_err("acol_charge: svooc canary tripped (%s: max=%u ap=%u temp=%u pcc_en=%u fcl=%u pcc=%u off=%#x/%#x/%#x/%#x/%#x/%#x) -> disabled\n",
		       why, cur_max, cur_ap, cur_temp, pcc_en, cur_fcl, cur_pcc,
		       g_sv_off_max, g_sv_off_ap, g_sv_off_temp,
		       g_sv_off_pcc_en, g_sv_off_fcl, g_sv_off_pcc);
}

/* 安全辅助函数地址范围（用于 LR 判别从 CP 3A 故障钳流与硬件安全超时） */
static unsigned long g_sv_intr_s, g_sv_intr_e;
static unsigned long g_sv_ibus_s, g_sv_ibus_e;
static unsigned long g_sv_ceh_s,  g_sv_ceh_e;
static unsigned long g_sv_safe_s, g_sv_safe_e;

static bool svooc_curr_kp_ok, svooc_notify_kp_ok, svooc_reset_kp_ok;
static bool svooc_warm_kp_ok, svooc_allow_warm_kp_ok, svooc_vphy_warm_kp_ok;
static bool svooc_txbuff_kp_ok;

/* 运行期会话态（受 svooc_lock 保护） */
static unsigned long g_sv_chip;
static u32 g_sv_stock_max;
static u32 g_sv_stock_ap;
static u32 g_sv_written_max;
static u32 g_sv_stock_fcl, g_sv_stock_pcc;
static bool g_sv_changed_fcl, g_sv_changed_pcc;
static u32 g_sv_cp_fault_cap;
static u8  g_sv_stock_pcc_en;
static bool g_sv_pcc_bypassed;

/* 首次 ASK_CURRENT_LEVEL 握手解锁会话态（受 svooc_lock 保护，reset_variables 清零） */
static unsigned long g_sv_init_chip;
static bool g_sv_init_handled;
static bool g_sv_init_sent;
static bool g_sv_init_need_rollback;
static u32  g_sv_init_orig;

static int svooc_ibus_ma;
static int svooc_init_cap_ma;

/* Only restore values that are still ours. A foreign value is never overwritten. */
static void acol_restore_word(unsigned long chip, int offset, u32 written, u32 stock)
{
	unsigned long addr = chip + (unsigned long)offset;
	enum acol_result result;

	if (offset <= 0 || !kaddr_valid(addr) || (addr & 3) || KADDR_MAX - addr < sizeof(u32)) {
		atomic_inc(&acol_skipped);
		return;
	}
	result = acol_release_word((u32 *)addr, written, stock);
	if (result == ACOL_RESTORED)
		atomic_inc(&acol_restored);
	else if (result == ACOL_REPLACED)
		atomic_inc(&acol_replaced);
	else
		atomic_inc(&acol_skipped);
}

static void svooc_restore_state_locked(void)
{
	unsigned long chip = g_sv_chip;
	u32 written = g_sv_written_max;

	if (chip && kaddr_valid(chip) && !(chip & 7)) {
		if (written > 0) {
			acol_restore_word(chip, g_sv_off_max, written, g_sv_stock_max);
			acol_restore_word(chip, g_sv_off_ap, written, g_sv_stock_ap);
		}
		if (g_sv_changed_fcl)
			acol_restore_word(chip, g_sv_off_fcl, 0, g_sv_stock_fcl);
		if (g_sv_changed_pcc)
			acol_restore_word(chip, g_sv_off_pcc, 0, g_sv_stock_pcc);
		if (g_sv_pcc_bypassed && g_sv_off_pcc_en > 0 && g_sv_stock_pcc_en == 1) {
			unsigned long a = chip + (unsigned long)g_sv_off_pcc_en;

			if (kaddr_valid(a) && READ_ONCE(*(const u8 *)a) == 0)
				WRITE_ONCE(*(u8 *)a, 1);
			if (kaddr_valid(a) && READ_ONCE(*(const u8 *)a) == 1)
				atomic_inc(&acol_restored);
			else
				atomic_inc(&acol_skipped);
		}
	}
	g_sv_written_max = 0;
	g_sv_changed_fcl = g_sv_changed_pcc = false;
	g_sv_pcc_bypassed = false;
	atomic_set(&svooc_req_lvl, 0);
}

static inline bool svooc_ma_valid(int v)
{
	return v == 0 || (v >= 300 && v <= 12700);
}

static int svooc_ibus_set(const char *val, const struct kernel_param *kp)
{
	int v = 0, ret = kstrtoint(val, 0, &v);
	unsigned long flags;

	if (ret)
		return ret;
	if (!svooc_ma_valid(v))
		return -EINVAL;
	if (atomic_read(&svooc_poisoned) && v != 0)
		return -EIO;
	svooc_lock(&flags);
	WRITE_ONCE(svooc_ibus_ma, v);
	if (v == 0)
		svooc_restore_state_locked();
	svooc_unlock(flags);
	return 0;
}

static int svooc_ibus_get(char *buf, const struct kernel_param *kp)
{
	int n = int_str(buf, READ_ONCE(svooc_ibus_ma));

	buf[n++] = '\n';
	return n;
}

static const struct kernel_param_ops __maybe_unused svooc_ibus_ops = {
	.set = svooc_ibus_set,
	.get = svooc_ibus_get,
};

static int svooc_init_cap_set(const char *val, const struct kernel_param *kp)
{
	int v = 0, ret = kstrtoint(val, 0, &v);

	if (ret)
		return ret;
	if (!svooc_ma_valid(v))
		return -EINVAL;
	if (atomic_read(&svooc_poisoned) && v != 0)
		return -EIO;
	WRITE_ONCE(svooc_init_cap_ma, v);
	return 0;
}

static int svooc_init_cap_get(char *buf, const struct kernel_param *kp)
{
	int n = int_str(buf, READ_ONCE(svooc_init_cap_ma));

	buf[n++] = '\n';
	return n;
}

static const struct kernel_param_ops __maybe_unused svooc_init_cap_ops = {
	.set = svooc_init_cap_set,
	.get = svooc_init_cap_get,
};

static int svooc_warm_hook_set(const char *val, const struct kernel_param *kp)
{
	return warm_hook_set_range(val, &svooc_warm_hook, WARM_SLOT_VOOC, WARM_SLOT_NUM);
}

static int svooc_warm_hook_get(char *buf, const struct kernel_param *kp)
{
	int n = int_str(buf, READ_ONCE(svooc_warm_hook));

	buf[n++] = '\n';
	return n;
}

static const struct kernel_param_ops __maybe_unused svooc_warm_hook_ops = {
	.set = svooc_warm_hook_set,
	.get = svooc_warm_hook_get,
};

/* 兼容 ColorOS 14/15（3-load：max/ap/temp）、ColorOS 16/17（4-load：max/ap/fcl/temp + pcc/pcc_en）
 * 与 ColorOS 16.0.10.600（5-load：Clang 将 batt_spec_curr = off_max + 4 提前加载至 store_idx 之前） */
static bool svooc_scan_set_fastchg_current(unsigned long fn)
{
	int n_insns = warm_fn_insns(fn, 512);
	int chip_reg = -1, off_expect = -1, store_idx = -1;
	int load_idx[16], load_off[16], n_loads = 0;
	int near[8], n_near = 0;
	int off_max, off_ap, off_fcl = 0, off_temp, off_pcc = 0, off_pcc_en = 0;
	int i, lim;

	if (n_insns < 32)
		return false;

	lim = n_insns < 64 ? n_insns : 64;
	for (i = 0; i < lim; i++) {
		u32 w = cv_rd32(fn + (unsigned long)i * 4);

		/* mov xR, x0 (R >= 19) */
		if ((w & 0xFFE0FFE0u) == 0xAA0003E0u && a64_rm(w) == 0u && a64_rd(w) >= 19u)
			chip_reg = (int)a64_rd(w);
		/* ldrb w*, [x0 or x_chip, #off_expect] */
		if (off_expect < 0 && a64_is_ldrb_uimm(w)) {
			u32 rn = a64_rn(w);
			int off = (int)a64_imm12(w);

			if ((rn == 0u || (chip_reg >= 0 && (int)rn == chip_reg)) &&
			    off >= 0x80 && off <= 0x300)
				off_expect = off;
		}
		if (chip_reg >= 0 && off_expect >= 0) {
			if (a64_is_ldr_w(w) && (int)a64_rn(w) == chip_reg) {
				int off = (int)(a64_imm12(w) * 4);

				if (off > off_expect && off <= off_expect + 0x60 && n_loads < 16) {
					load_idx[n_loads] = i;
					load_off[n_loads] = off;
					n_loads++;
				}
			}
			if (a64_is_str_w(w) && (int)a64_rn(w) == chip_reg &&
			    (int)(a64_imm12(w) * 4) == off_expect) {
				store_idx = i;
				break;
			}
		}
	}
	if (chip_reg < 0 || off_expect < 0 || store_idx < 0)
		return false;

	for (i = 0; i < n_loads; i++) {
		if (load_idx[i] >= store_idx - 16 && load_idx[i] < store_idx && n_near < 8)
			near[n_near++] = load_off[i];
	}

	/* C16.0.10.600 (OPD2506/OPD2601/PMG110/PMH110): Clang 将紧随其后使用的 batt_spec_curr
	 * (off_max + 4) 提前加载到 store_idx 之前，滤除该唯一偏移即可还原标准 4-load 序列。 */
	if (n_near == 5) {
		int filt[8], nf = 0, dropped = 0;

		for (i = 0; i < n_near; i++) {
			if (i > 0 && near[i] == near[0] + 4 && dropped == 0) {
				dropped = 1;
				continue;
			}
			filt[nf++] = near[i];
		}
		if (dropped == 1 && nf == 4) {
			for (i = 0; i < 4; i++)
				near[i] = filt[i];
			n_near = 4;
		}
	}

	if (n_near == 4) {
		int cand_pcc, cand_pcc_en;
		bool has_pcc = false, has_pcc_en = false;

		off_max  = near[0];
		off_ap   = near[1];
		off_fcl  = near[2];
		off_temp = near[3];
		if (!(off_expect < off_max && off_max < off_ap && off_ap < off_temp && off_temp < off_fcl))
			return false;

		cand_pcc = off_fcl - 4;
		cand_pcc_en = cand_pcc - 3;
		for (i = store_idx; i < n_insns; i++) {
			u32 w = cv_rd32(fn + (unsigned long)i * 4);

			if (a64_is_str_w(w) && (int)a64_rn(w) == chip_reg &&
			    (int)(a64_imm12(w) * 4) == cand_pcc)
				has_pcc = true;
			if (a64_is_ldrb_uimm(w) && (int)a64_rn(w) == chip_reg &&
			    (int)a64_imm12(w) == cand_pcc_en)
				has_pcc_en = true;
		}
		if (has_pcc) {
			off_pcc = cand_pcc;
			if (has_pcc_en)
				off_pcc_en = cand_pcc_en;
		}
	} else if (n_near == 3) {
		off_max  = near[0];
		off_ap   = near[1];
		off_temp = near[2];
		if (!(off_expect < off_max && off_max < off_ap && off_ap < off_temp))
			return false;
	} else {
		return false;
	}

	g_sv_off_expect = off_expect;
	g_sv_off_max    = off_max;
	g_sv_off_ap     = off_ap;
	g_sv_off_temp   = off_temp;
	g_sv_off_fcl    = off_fcl;
	g_sv_off_pcc    = off_pcc;
	g_sv_off_pcc_en = off_pcc_en;

	/* 顺带解码 adapter_type 偏移（ldr wR, [xChip, #off]; cmp wR, #1; b.hi，55/55 镜像唯一命中） */
	{
		int at_found = -1, at_cnt = 0;

		for (i = 0; i < n_insns; i++) {
			u32 w = cv_rd32(fn + (unsigned long)i * 4);
			u32 rt;
			int off, d, e;

			if (!a64_is_ldr_w(w) || (int)a64_rn(w) != chip_reg)
				continue;
			off = (int)(a64_imm12(w) * 4);
			if (off < 0x180 || off > 0x400)
				continue;
			rt = a64_rd(w);
			for (d = 1; d <= 3 && i + d < n_insns; d++) {
				u32 nw = cv_rd32(fn + (unsigned long)(i + d) * 4);

				if (a64_is_cmp_w_1(nw) && a64_rn(nw) == rt) {
					for (e = 1; e <= 3 && i + d + e < n_insns; e++) {
						u32 bw = cv_rd32(fn + (unsigned long)(i + d + e) * 4);

						if (a64_is_bhi(bw)) {
							if (off != at_found) {
								at_found = off;
								at_cnt++;
							}
							break;
						}
					}
					break;
				}
			}
		}
		if (at_cnt == 1)
			g_sv_off_adapter_type = at_found;
	}
	return true;
}

/* 交叉校验 oplus_voocphy_reset_variables 中 current_default == off_expect - 4
 * （ldr wR, [xChip, #off_expect-4]; ... str wR, [xChip, #off_expect]） */
static bool svooc_verify_default_curr(unsigned long fn, int off_expect)
{
	int n_insns = warm_fn_insns(fn, 256);
	int chip_reg = -1, off_def = off_expect - 4;
	int i, d, lim;

	if (off_expect <= 4 || n_insns < 24)
		return false;
	lim = n_insns < 20 ? n_insns : 20;
	for (i = 0; i < lim; i++) {
		u32 w = cv_rd32(fn + (unsigned long)i * 4);

		if ((w & 0xFFE0FFE0u) == 0xAA0003E0u && a64_rm(w) == 0u && a64_rd(w) >= 19u) {
			chip_reg = (int)a64_rd(w);
			break;
		}
	}
	if (chip_reg < 0)
		return false;

	for (i = 0; i < n_insns; i++) {
		u32 w = cv_rd32(fn + (unsigned long)i * 4);

		if (a64_is_ldr_w(w) && (int)a64_rn(w) == chip_reg &&
		    (int)(a64_imm12(w) * 4) == off_def) {
			u32 rt = a64_rd(w);

			for (d = 1; d < 20 && i + d < n_insns; d++) {
				u32 nw = cv_rd32(fn + (unsigned long)(i + d) * 4);

				if (a64_is_str_w(nw) && (int)a64_rn(nw) == chip_reg &&
				    a64_rd(nw) == rt &&
				    (int)(a64_imm12(nw) * 4) == off_expect)
					return true;
			}
		}
	}
	return false;
}

/* 扫描 oplus_voocphy_set_txbuff 解码 tx_buff 与 adapter_ask_cmd 偏移（兼容对齐 ldrh 与奇地址 ldurh，
 * 要求唯一满足 off_ask_cmd == off_txbuff + 4 的候选对） */
static bool svooc_scan_set_txbuff(unsigned long fn, int *tx_out, int *cmd_out)
{
	int n_insns = warm_fn_insns(fn, 256);
	int chip_reg = -1;
	int tx_offs[8], n_tx = 0, cmd_offs[16], n_cmd = 0;
	int pair_tx = -1, pair_cmd = -1, n_pairs = 0;
	int i, j, lim;

	if (n_insns < 16)
		return false;
	lim = n_insns < 20 ? n_insns : 20;
	for (i = 0; i < lim; i++) {
		u32 w = cv_rd32(fn + (unsigned long)i * 4);

		if ((w & 0xFFE0FFE0u) == 0xAA0003E0u && a64_rm(w) == 0u && a64_rd(w) >= 19u) {
			chip_reg = (int)a64_rd(w);
			break;
		}
	}
	if (chip_reg < 0)
		return false;

	for (i = 0; i < n_insns; i++) {
		u32 w = cv_rd32(fn + (unsigned long)i * 4);
		u32 rn = a64_rn(w);

		if ((int)rn != chip_reg && rn != 0u)
			continue;
		if (a64_is_ldrh_uimm(w) || a64_is_ldurh(w)) {
			int off = a64_is_ldrh_uimm(w) ? (int)(a64_imm12(w) * 2) : a64_imm9_s(w);

			if (off >= 0x40 && off <= 0x200) {
				bool dup = false;

				for (j = 0; j < n_tx; j++)
					if (tx_offs[j] == off)
						dup = true;
				if (!dup && n_tx < 8)
					tx_offs[n_tx++] = off;
			}
		}
		if (a64_is_ldrb_uimm(w) && i + 1 < n_insns) {
			u32 nw = cv_rd32(fn + (unsigned long)(i + 1) * 4);
			int off = (int)a64_imm12(w);

			if (off >= 0x40 && off <= 0x200 &&
			    a64_is_cmp_w_1(nw) && a64_rn(nw) == a64_rd(w)) {
				bool dup = false;

				for (j = 0; j < n_cmd; j++)
					if (cmd_offs[j] == off)
						dup = true;
				if (!dup && n_cmd < 16)
					cmd_offs[n_cmd++] = off;
			}
		}
	}
	for (i = 0; i < n_tx; i++) {
		for (j = 0; j < n_cmd; j++) {
			if (cmd_offs[j] == tx_offs[i] + 4) {
				pair_tx = tx_offs[i];
				pair_cmd = cmd_offs[j];
				n_pairs++;
			}
		}
	}
	if (n_pairs != 1)
		return false;
	*tx_out = pair_tx;
	*cmd_out = pair_cmd;
	return true;
}

/* 扫描 oplus_voocphy_ap_event_handle 解码 chip->adjust_curr (u8) 偏移：
 * 匹配唯一的 ldrb [xChip, #off] (-10..-1) + BL (oplus_voocphy_set_fastchg_current) + strb [xChip, #off] (+1..+4) */
static bool svooc_scan_ap_adjust_curr(unsigned long fn, int *adj_out)
{
	int n_insns = warm_fn_insns(fn, 256);
	int chip_reg = -1, found = -1, cnt = 0;
	int i, d, b, lim;

	if (n_insns < 16)
		return false;

	lim = n_insns < 20 ? n_insns : 20;
	for (i = 0; i < lim; i++) {
		u32 w = cv_rd32(fn + (unsigned long)i * 4);

		if ((w & 0xFFC00000u) == 0xF9400000u && a64_rn(w) == 0u && a64_rd(w) >= 19u) {
			chip_reg = (int)a64_rd(w);
			break;
		}
	}
	if (chip_reg < 0)
		return false;

	for (i = 0; i < n_insns; i++) {
		u32 w = cv_rd32(fn + (unsigned long)i * 4);

		if ((w & 0xFC000000u) != 0x94000000u)
			continue;
		for (d = 1; d <= 4 && i + d < n_insns; d++) {
			u32 nw = cv_rd32(fn + (unsigned long)(i + d) * 4);
			int off;

			if ((nw & 0xFFC00000u) != 0x39000000u || (int)a64_rn(nw) != chip_reg)
				continue;
			off = (int)a64_imm12(nw);
			if (off < 0x100 || off > 0x300)
				continue;
			for (b = 1; b <= 10 && i >= b; b++) {
				u32 pw = cv_rd32(fn + (unsigned long)(i - b) * 4);

				if (a64_is_ldrb_uimm(pw) && (int)a64_rn(pw) == chip_reg &&
				    (int)a64_imm12(pw) == off) {
					if (off != found) {
						found = off;
						cnt++;
					}
					break;
				}
			}
		}
	}
	if (cnt != 1 || found < 0x100)
		return false;
	*adj_out = found;
	return true;
}

static bool svooc_verify_notify_fn(unsigned long fn)
{
	int n_insns = warm_fn_insns(fn, 512);
	bool has_sub4b = false, has_mov58 = false;
	int i, lim;

	if (n_insns < 32)
		return false;
	lim = n_insns < 48 ? n_insns : 48;
	for (i = 0; i < lim; i++) {
		u32 w = cv_rd32(fn + (unsigned long)i * 4);

		if ((w & 0x7FC00000u) == 0x51000000u && a64_imm12(w) == 0x4Bu) {
			has_sub4b = true;
			break;
		}
	}
	for (i = 0; i < n_insns; i++) {
		u32 w = cv_rd32(fn + (unsigned long)i * 4);

		if ((w & 0xFFE00000u) == 0x52800000u && (((w >> 5) & 0xFFFFu) == 0x58u)) {
			has_mov58 = true;
			break;
		}
	}
	return has_sub4b && has_mov58;
}

/* 统一扫描 C16/17 oplus_vooc_query_temp_range 与 C14/15 oplus_vooc_get_temp_range：
 * 成对绑定最近的可选默认温区（cmn #-22，允许中间插 0..1 条非分支 mov）与连续活动温区表（cmp wTemp） */
static bool svooc_scan_vooc_temp_range(unsigned long fn, int *nh_out, int *def_out)
{
	int n_insns = warm_fn_insns(fn, 256);
	u32 base_mask = warm_scan_base_mask(fn, n_insns);
	u32 temp_mask = 1u << 1;
	int last_def = -1, best_def = -1, last_act = -1, prev_act = -1, n_act = 0;
	int i, d, lim;

	if (n_insns < 24)
		return false;

	lim = n_insns < 24 ? n_insns : 24;
	for (i = 0; i < lim; i++) {
		u32 w = cv_rd32(fn + (unsigned long)i * 4);

		if ((w & 0xFFE0FFE0u) == 0x2A0003E0u && a64_rm(w) == 1u && a64_rd(w) < 31u)
			temp_mask |= (1u << a64_rd(w));
	}

	for (i = 0; i + 1 < n_insns; i++) {
		u32 w = cv_rd32(fn + (unsigned long)i * 4);
		u32 rt;
		int off;
		bool matched_def = false;

		if (!a64_is_ldr_w(w) || !(base_mask & (1u << a64_rn(w))))
			continue;
		rt = a64_rd(w);
		off = (int)(a64_imm12(w) * 4);

		for (d = 1; d <= 2 && i + d < n_insns; d++) {
			u32 nw = cv_rd32(fn + (unsigned long)(i + d) * 4);

			if ((nw & 0xFFC0001Fu) == 0x3100001Fu &&
			    a64_rn(nw) == rt && a64_imm12(nw) == 0x16u &&
			    off >= 0x80 && off <= 0x200) {
				last_def = off;
				matched_def = true;
				break;
			}
			if (a64_is_branch(nw))
				break;
		}
		if (matched_def)
			continue;

		for (d = 1; d <= 2 && i + d < n_insns; d++) {
			u32 nw = cv_rd32(fn + (unsigned long)(i + d) * 4);

			if ((nw & 0xFFE0FC1Fu) == 0x6B00001Fu && off >= 0x400) {
				u32 rn = a64_rn(nw);
				u32 rm = a64_rm(nw);

				if ((rn == rt && (temp_mask & (1u << rm))) ||
				    ((temp_mask & (1u << rn)) && rm == rt)) {
					if (n_act > 0 && off != prev_act + 4)
						break;
					prev_act = off;
					last_act = off;
					if (last_def >= 0x80)
						best_def = last_def;
					n_act++;
					break;
				}
			}
			if (a64_is_branch(nw))
				break;
		}
	}

	if (best_def < 0x80 || last_act < 0x400 || n_act < 4)
		return false;
	*def_out = best_def;
	*nh_out  = last_act;
	return true;
}

/* 扫描 oplus_voocphy_check_fastchg_real_allow 定位 voocphy 侧独立存储的 vooc_normal_high_temp
 * （唯一 ldr + sub #0x14 42℃滞回特征；其备份在 off_nh + 4）与 vooc_high_temp（尾段 4 连载第 4 项） */
static bool svooc_scan_vphy_real_allow(unsigned long fn, int *nh_out, int *hi_out)
{
	int n_insns = warm_fn_insns(fn, 256);
	u32 base_mask = warm_scan_base_mask(fn, n_insns);
	int sub20_idx = -1, off_nh = -1, sub20_cnt = 0;
	int tail_loads[8], n_tail = 0;
	int i, lim;

	if (n_insns < 32)
		return false;

	for (i = 0; i + 1 < n_insns; i++) {
		u32 w0 = cv_rd32(fn + (unsigned long)i * 4);
		u32 w1 = cv_rd32(fn + (unsigned long)(i + 1) * 4);

		if (a64_is_ldr_w(w0) && (base_mask & (1u << a64_rn(w0))) &&
		    a64_is_sub_wi(w1) && a64_imm12(w1) == 0x14u &&
		    a64_rn(w1) == a64_rd(w0) && a64_rd(w1) == a64_rd(w0)) {
			int off = (int)(a64_imm12(w0) * 4);

			if (off >= 0x80 && off <= 0x200) {
				sub20_idx = i;
				off_nh = off;
				sub20_cnt++;
			}
		}
	}
	if (sub20_cnt != 1 || sub20_idx < 0)
		return false;

	lim = sub20_idx + 40 < n_insns ? sub20_idx + 40 : n_insns;
	for (i = sub20_idx + 2; i < lim && n_tail < 8; i++) {
		u32 w = cv_rd32(fn + (unsigned long)i * 4);

		if (a64_is_ldr_w(w) && (base_mask & (1u << a64_rn(w)))) {
			int off = (int)(a64_imm12(w) * 4);

			if (off > off_nh && off <= off_nh + 0x60)
				tail_loads[n_tail++] = off;
		}
	}
	if (n_tail < 4 || tail_loads[1] != tail_loads[0] + 4 || tail_loads[3] != tail_loads[2] + 4)
		return false;

	*nh_out = off_nh;
	*hi_out = tail_loads[3];
	return true;
}

static inline bool addr_in_range(unsigned long a, unsigned long s, unsigned long e)
{
	return s != 0 && a >= s && a < e;
}

/* 校验调用点是否为真从 CP 故障 3.0A 钳流路径（53/53 镜像 265/265 故障点实证）：
 * oplus_voocphy_ibus_check_event_handle 含一处常规周期调用（不写 current_max）与一处故障调用；
 * 仅当 bl 前 8 条指令内确有写回 chip->current_max (str w*, [x*, #g_sv_off_max]) 时才判定为故障调用点。 */
static bool svooc_is_cp_fault_lr(unsigned long lr)
{
	unsigned long fn_s = 0;
	int k;

	if (addr_in_range(lr, g_sv_intr_s, g_sv_intr_e))
		fn_s = g_sv_intr_s;
	else if (addr_in_range(lr, g_sv_ibus_s, g_sv_ibus_e))
		fn_s = g_sv_ibus_s;
	else if (addr_in_range(lr, g_sv_ceh_s, g_sv_ceh_e))
		fn_s = g_sv_ceh_s;
	else
		return false;

	if (g_sv_off_max <= 0 || (lr & 3) || lr < fn_s + 8 || !kaddr_valid(lr - 4))
		return false;

	for (k = 2; k <= 9 && lr >= fn_s + (unsigned long)k * 4; k++) {
		unsigned long insn_a = lr - (unsigned long)k * 4;
		u32 w;

		if (!kaddr_valid(insn_a))
			break;
		w = cv_rd32(insn_a);
		if (a64_is_str_w(w) && (int)(a64_imm12(w) * 4) == g_sv_off_max)
			return true;
	}
	return false;
}

static int svooc_curr_pre(struct kprobe *kp, struct pt_regs *regs)
{
	unsigned long chip = (unsigned long)regs->regs[0];
	unsigned long lr   = (unsigned long)regs->regs[30];
	unsigned long max_a, ap_a, temp_a, flags;
	u32 cur_max, cur_ap, cur_temp, cur_fcl = 0, cur_pcc = 0, req_lvl;
	u8 pcc_en_v = 0;
	bool has_pcc_en = false, has_fcl = false, has_pcc = false;
	const char *canary_why = NULL;
	int req_ma;

	if (atomic_read(&svooc_poisoned))
		return 0;
	if (!kaddr_valid(chip) || (chip & 7))
		return 0;

	/* Ignore a VOOC dispatch which raced the userspace protocol change. */
	if (g_sv_off_adapter_type <= 0 ||
	    puc_rd_u32((const void *)(chip + g_sv_off_adapter_type)) != 2)
		return 0;
	atomic_inc(&svooc_ap_seen);

	/* 协同捕获 WARM_SLOT_VPHY（在 svooc_lock 外调用避免锁嵌套）：
	 * C14 机型无 query_temp_range（VPHY 为唯一 SVOOC 温区槽），C15–C17 冷插电也常错过
	 * check_fastchg_real_allow 首帧；在运行期同 chip 指针上补捕获即可 100% 保证生效。 */
	if (svooc_vphy_warm_kp_ok && READ_ONCE(svooc_warm_hook) &&
	    !READ_ONCE(warm_slots[WARM_SLOT_VPHY].active))
		warm_handle_gated(WARM_SLOT_VPHY, chip,
				  g_vphy_ra_nh, g_vphy_ra_nh + 4, g_vphy_ra_hi, &svooc_warm_hook);

	max_a  = chip + (unsigned long)g_sv_off_max;
	ap_a   = chip + (unsigned long)g_sv_off_ap;
	temp_a = chip + (unsigned long)g_sv_off_temp;
	if (!kaddr_valid(max_a) || (max_a & 3) ||
	    !kaddr_valid(ap_a) || (ap_a & 3) ||
	    !kaddr_valid(temp_a) || (temp_a & 3))
		return 0;

	cur_max  = puc_rd_u32((const void *)max_a);
	cur_ap   = puc_rd_u32((const void *)ap_a);
	cur_temp = puc_rd_u32((const void *)temp_a);

	if (g_sv_off_pcc_en > 0) {
		unsigned long pe_a = chip + (unsigned long)g_sv_off_pcc_en;

		if (!kaddr_valid(pe_a))
			return 0;
		pcc_en_v = READ_ONCE(*(const u8 *)pe_a);
		has_pcc_en = true;
	}
	if (g_sv_off_fcl > 0) {
		unsigned long fcl_a = chip + (unsigned long)g_sv_off_fcl;

		if (!kaddr_valid(fcl_a) || (fcl_a & 3))
			return 0;
		cur_fcl = puc_rd_u32((const void *)fcl_a);
		has_fcl = true;
	}
	if (g_sv_off_pcc > 0) {
		unsigned long pcc_a = chip + (unsigned long)g_sv_off_pcc;

		if (!kaddr_valid(pcc_a) || (pcc_a & 3))
			return 0;
		cur_pcc = puc_rd_u32((const void *)pcc_a);
		has_pcc = true;
	}

	/* 运行期值域金丝雀（防 OTA 结构体偏移错位导致写坏相邻堆字段）：
	 * - cur_max / cur_pcc 为 7-bit 协议档位（0..127，54 机型实测 current_default <= 110）；
	 * - cur_ap / cur_temp / cur_fcl 兼容 1S 机型 IBAT/100 尺度（实测 OPD2506=182, PMH110=146，上限 250）；
	 * - pcc_support 必须为布尔 0/1。任一越界则零写入、清目标并永久熔断。 */
	if (cur_max > 127u)
		canary_why = "cur_max";
	else if (cur_ap > 250u)
		canary_why = "cur_ap";
	else if (cur_temp > 250u)
		canary_why = "cur_temp";
	else if (has_pcc_en && pcc_en_v > 1u)
		canary_why = "pcc_en";
	else if (has_fcl && cur_fcl > 250u)
		canary_why = "cur_fcl";
	else if (has_pcc && cur_pcc > 127u)
		canary_why = "cur_pcc";

	if (canary_why) {
		svooc_lock(&flags);
		WRITE_ONCE(svooc_ibus_ma, 0);
		WRITE_ONCE(svooc_init_cap_ma, 0);
		svooc_restore_state_locked();
		svooc_unlock(flags);
		svooc_canary_trip(canary_why, cur_max, cur_ap, cur_temp,
				  pcc_en_v, cur_fcl, cur_pcc);
		return 0;
	}

	svooc_lock(&flags);
	if (chip != g_sv_chip) {
		if (g_sv_written_max || g_sv_pcc_bypassed) {
			/* A changed object without a matching reset is not a fresh session. */
			atomic_set(&svooc_poisoned, 1);
			atomic_inc(&acol_skipped);
			g_sv_chip = 0;
			svooc_unlock(flags);
			return 0;
		}
		g_sv_chip = chip;
		g_sv_stock_max = (cur_max > 0 && cur_max <= 127) ? cur_max : 0;
		g_sv_stock_ap  = (cur_ap > 0 && cur_ap <= 250) ? cur_ap : 0;
		g_sv_written_max = 0;
		g_sv_cp_fault_cap = 0;
		g_sv_stock_pcc_en = 0;
		g_sv_pcc_bypassed = false;
	} else {
		if (cur_max > 0 && cur_max <= 127 && cur_max != g_sv_written_max) {
			if (g_sv_stock_max == 0 || cur_max < g_sv_stock_max)
				g_sv_stock_max = cur_max;
		}
		if (cur_ap > 0 && cur_ap <= 250 && cur_ap != g_sv_written_max)
			g_sv_stock_ap = cur_ap;
	}

	/* 从电荷泵异常 / IBUS 故障 3.0A 钳流保护：
	 * 必须同时满足 cur_max != g_sv_written_max（防模块自身 <=3000mA 起步电流自锁死）
	 * 且调用点指令窗确证写回 chip->current_max（排除 ibus_check_event_handle 常规周期调用）。 */
	if (cur_max > 0 && cur_max <= 30 &&
	    cur_max != g_sv_written_max &&
	    svooc_is_cp_fault_lr(lr)) {
		if (g_sv_cp_fault_cap == 0 || cur_max < g_sv_cp_fault_cap)
			g_sv_cp_fault_cap = cur_max;
	}

	req_ma = READ_ONCE(svooc_ibus_ma);
	if (req_ma < 300 || !g_sv_stock_max || !g_sv_stock_ap) {
		svooc_unlock(flags);
		return 0;
	}

	req_lvl = (u32)(req_ma / 100);
	if (req_lvl < 3)
		req_lvl = 3;
	if (req_lvl > 127)
		req_lvl = 127;
	if (g_sv_cp_fault_cap > 0 && req_lvl > g_sv_cp_fault_cap)
		req_lvl = g_sv_cp_fault_cap;
	if (cur_temp >= 10 && cur_temp <= 127 && req_lvl > cur_temp)
		req_lvl = cur_temp;

	/* PCC 绕过：暂存并置 0 pcc_support，防止函数尾部把 current_pcc 写回覆写 current_expect */
	if (has_pcc_en) {
		unsigned long pe_a = chip + (unsigned long)g_sv_off_pcc_en;

		if (READ_ONCE(*(const u8 *)pe_a) == 1) {
			g_sv_stock_pcc_en = 1;
			WRITE_ONCE(*(u8 *)pe_a, 0);
			g_sv_pcc_bypassed = true;
		}
	}

	WRITE_ONCE(*(u32 *)max_a, req_lvl);
	WRITE_ONCE(*(u32 *)ap_a,  req_lvl);
	if (has_fcl && cur_fcl) {
		g_sv_stock_fcl = cur_fcl;
		g_sv_changed_fcl = true;
		WRITE_ONCE(*(u32 *)(chip + (unsigned long)g_sv_off_fcl), 0);
	}
	if (has_pcc && cur_pcc) {
		g_sv_stock_pcc = cur_pcc;
		g_sv_changed_pcc = true;
		WRITE_ONCE(*(u32 *)(chip + (unsigned long)g_sv_off_pcc), 0);
	}
	g_sv_written_max = req_lvl;
	atomic_set(&svooc_req_lvl, (int)req_lvl);
	atomic_inc(&svooc_curr_patched);
	svooc_unlock(flags);
	return 0;
}

static int svooc_notify_pre(struct kprobe *kp, struct pt_regs *regs)
{
	unsigned long lr;
	int cnt;

	if (!READ_ONCE(svooc_full_hook) || atomic_read(&svooc_poisoned) ||
	    !READ_ONCE(g_sv_chip) || !atomic_read(&svooc_req_lvl))
		return 0;
	if ((u32)regs->regs[1] != 0x5Au)
		return 0;
	/* 严格放行硬件安全定时器超时（oplus_voocphy_safe_event_handle） */
	lr = (unsigned long)regs->regs[30];
	if (addr_in_range(lr, g_sv_safe_s, g_sv_safe_e))
		return 0;

	/* FAST_NOTIFY_ONGOING：维持通信不复位 VOOCPHY（queue_delayed_work_on 天然幂等去重） */
	regs->regs[1] = 0x58u;
	cnt = atomic_inc_return(&svooc_full_blocked);
	if ((cnt <= 3 || (cnt % 20) == 0) && READ_ONCE(svooc_debug))
		pr_info("acol_charge: svooc suppress FAST_NOTIFY_FULL (0x5a->0x58, cnt=%d)\n", cnt);
	return 0;
}

static int svooc_txbuff_pre(struct kprobe *kp, struct pt_regs *regs)
{
	int init_ma = READ_ONCE(svooc_init_cap_ma);
	bool pending_rb = READ_ONCE(g_sv_init_need_rollback);
	unsigned long chip = (unsigned long)regs->regs[0];
	unsigned long tx0_a, tx1_a, cmd_a, atype_a, exp_a, max_a, def_a, temp_a;
	unsigned long flags;
	u8 ask_cmd, tx0, tx1;
	u32 atype, cur_exp, cur_max, cur_def, cur_temp, tgt_lvl;

	/* 无待回落事务时：仅在用户态预授权解锁时放行；
	 * 不因 svooc_ibus_ma >= 300 短路，确保启动瞬断或会话中途掉电重握手仍能解锁首帧上限。 */
	if (atomic_read(&svooc_poisoned))
		return 0;
	if (!pending_rb && init_ma < 300)
		return 0;
	if (!kaddr_valid(chip) || (chip & 7))
		return 0;

	cmd_a = chip + (unsigned long)g_sv_off_ask_cmd;
	if (!kaddr_valid(cmd_a))
		return 0;
	ask_cmd = READ_ONCE(*(const u8 *)cmd_a);

	/* 第 2 步协议层确定性回落（53/53 全兼容，不依赖 fcl_support / 2000ms ap_event）：
	 * 首次解锁后在紧随其后的首帧 GET_BATT_VOL (0x01) 放行真实电压，并置 adjust_curr=5；
	 * 下一帧 GET_BATT_VOL (~50-100ms) 原厂协议栈自动回 0x1f 触发二次 ASK_CURRENT_LEVEL，
	 * 立即把充电器拉回当前 current_expect（未接管=原厂起步档，已接管=当前安全期望），
	 * 避免 req_lvl == cur_exp 时 set_fastchg_current 返回 0 导致适配器目标与 current_pwd 失步。 */
	if (ask_cmd == 0x01u) {
		bool armed_rb = false;

		if (!pending_rb)
			return 0;
		svooc_lock(&flags);
		if (g_sv_init_need_rollback && chip == g_sv_init_chip) {
			g_sv_init_need_rollback = false;
			if (g_sv_off_adjust_curr > 0) {
				unsigned long adj_a = chip + (unsigned long)g_sv_off_adjust_curr;

				if (kaddr_valid(adj_a) && READ_ONCE(*(const u8 *)adj_a) == 0) {
					WRITE_ONCE(*(u8 *)adj_a, 5u);
					armed_rb = true;
				}
			}
		}
		svooc_unlock(flags);
		if (armed_rb && READ_ONCE(svooc_debug))
			pr_info("acol_charge: svooc init handshake rollback armed (adjust_curr=5)\n");
		return 0;
	}

	if (ask_cmd != 0x03u)	/* ASK_CURRENT_LEVEL */
		return 0;
	if (init_ma < 300 || g_sv_off_adjust_curr <= 0)
		return 0;

	tx0_a   = chip + (unsigned long)g_sv_off_txbuff;
	tx1_a   = tx0_a + 1;
	atype_a = chip + (unsigned long)g_sv_off_adapter_type;
	exp_a   = chip + (unsigned long)g_sv_off_expect;
	max_a   = chip + (unsigned long)g_sv_off_max;
	def_a   = chip + (unsigned long)(g_sv_off_expect - 4);
	temp_a  = chip + (unsigned long)g_sv_off_temp;

	if (!kaddr_valid(tx0_a) || !kaddr_valid(tx1_a) ||
	    !kaddr_valid(atype_a) || (atype_a & 3) || !kaddr_valid(exp_a) || (exp_a & 3) ||
	    !kaddr_valid(max_a) || (max_a & 3) || !kaddr_valid(def_a) || (def_a & 3) ||
	    !kaddr_valid(temp_a) || (temp_a & 3))
		return 0;

	atype = puc_rd_u32((const void *)atype_a);
	if (atype != 2u)	/* 仅放行 SVOOC，绝不碰 VOOC 2.0/3.0 */
		return 0;

	svooc_lock(&flags);
	if (chip != g_sv_init_chip) {
		g_sv_init_chip = chip;
		g_sv_init_handled = false;
		g_sv_init_sent = false;
		g_sv_init_need_rollback = false;
		g_sv_init_orig = 0;
	}
	if (g_sv_init_handled || READ_ONCE(svooc_init_cap_ma) != init_ma) {
		svooc_unlock(flags);
		return 0;
	}

	tx0      = READ_ONCE(*(const u8 *)tx0_a);
	tx1      = READ_ONCE(*(const u8 *)tx1_a);
	cur_exp  = puc_rd_u32((const void *)exp_a);
	cur_max  = puc_rd_u32((const void *)max_a);
	cur_def  = puc_rd_u32((const void *)def_a);
	cur_temp = puc_rd_u32((const void *)temp_a);

	/* 逐字节自校验 fail-closed：非标准打包/移位帧/PCC/未知 ROM 格式一律原样放行 */
	if (cur_exp < 1 || cur_exp > 127 || (tx0 & 0x7Fu) != cur_exp || (tx1 & 0xFCu) != 0) {
		svooc_unlock(flags);
		return 0;
	}
	if (cur_max < 1 || cur_max > 127 || cur_def < 10 || cur_def > 127 ||
	    cur_temp < 10 || cur_temp > 127) {
		svooc_unlock(flags);
		return 0;
	}

	tgt_lvl = (u32)(init_ma / 100);
	if (tgt_lvl > 127)
		tgt_lvl = 127;
	if (tgt_lvl > cur_def)
		tgt_lvl = cur_def;
	if (tgt_lvl > cur_temp)
		tgt_lvl = cur_temp;
	if (g_sv_cp_fault_cap > 0 && tgt_lvl > g_sv_cp_fault_cap)
		tgt_lvl = g_sv_cp_fault_cap;

	g_sv_init_orig = cur_exp;
	g_sv_init_handled = true;

	/* 仅覆写 tx_buff[0] 低 7 位向充电器解锁会话上限；当 adjust_curr 偏移已解码时保持
	 * current_expect / current_max / current_pwd 全程为安全原厂值，在首帧 0x01 后立即
	 * 通过协议层 0x1f 拉回 orig_lvl。缺少 adjust_curr 时不启用首帧。
	 * 放行接管态重握手下 svooc_curr_pre 刚写入 g_sv_written_max 的窄竞态（仍禁止 cur_max < cur_exp）。 */
	if (tgt_lvl > cur_exp &&
	    (cur_max == cur_exp ||
	     (g_sv_written_max > 0 && cur_max == g_sv_written_max && cur_exp <= cur_max))) {
		WRITE_ONCE(*(u8 *)tx0_a, (u8)((tx0 & 0x80u) | (tgt_lvl & 0x7Fu)));
		g_sv_init_need_rollback = true;
		g_sv_init_sent = true;
		svooc_unlock(flags);
		if (READ_ONCE(svooc_debug))
			pr_info("acol_charge: svooc init handshake unlocked %u -> %u (max stays %u, proto_rb=%d)\n",
				cur_exp, tgt_lvl, cur_max, g_sv_off_adjust_curr > 0 ? 1 : 0);
		return 0;
	}
	svooc_unlock(flags);
	return 0;
}

static int svooc_reset_pre(struct kprobe *kp, struct pt_regs *regs)
{
	unsigned long flags;

	svooc_lock(&flags);
	svooc_restore_state_locked();
	g_sv_chip = 0;
	g_sv_stock_max = 0;
	g_sv_stock_ap = 0;
	g_sv_cp_fault_cap = 0;
	g_sv_stock_pcc_en = 0;
	g_sv_init_chip = 0;
	g_sv_init_handled = false;
	g_sv_init_sent = false;
	g_sv_init_need_rollback = false;
	g_sv_init_orig = 0;
	svooc_unlock(flags);
	return 0;
}

static int svooc_warm_pre(struct kprobe *kp, struct pt_regs *regs)
{
	warm_handle_gated(WARM_SLOT_VOOC, (unsigned long)regs->regs[0],
			  g_vooc_qtr_nh, g_vooc_qtr_def, g_vooc_qtr_def + 4, &svooc_warm_hook);
	return 0;
}

static int svooc_vphy_warm_pre(struct kprobe *kp, struct pt_regs *regs)
{
	warm_handle_gated(WARM_SLOT_VPHY, (unsigned long)regs->regs[0],
			  g_vphy_ra_nh, g_vphy_ra_nh + 4, g_vphy_ra_hi, &svooc_warm_hook);
	return 0;
}

static struct kprobe svooc_curr_kp       = { .pre_handler = svooc_curr_pre      };
static struct kprobe svooc_notify_kp     = { .pre_handler = svooc_notify_pre    };
static struct kprobe svooc_reset_kp      = { .pre_handler = svooc_reset_pre     };
static struct kprobe svooc_warm_kp       = { .pre_handler = svooc_warm_pre      };
static struct kprobe svooc_allow_warm_kp = { .pre_handler = svooc_warm_pre      };
static struct kprobe svooc_vphy_warm_kp  = { .pre_handler = svooc_vphy_warm_pre };
static struct kprobe svooc_txbuff_kp     = { .pre_handler = svooc_txbuff_pre    };

static int svooc_stat_get(char *buf, const struct kernel_param *kp)
{
	int n = 0;
	const struct warm_slot *ws = &warm_slots[WARM_SLOT_VOOC];
	bool vw_cap = READ_ONCE(warm_slots[WARM_SLOT_VPHY].captured);
	bool w_cap = READ_ONCE(ws->captured);
	bool vw_act = READ_ONCE(warm_slots[WARM_SLOT_VPHY].active);
	unsigned long flags;
	u32 cp_fault, init_orig;
	bool pcc_byp, init_sent;

	svooc_lock(&flags);
	cp_fault  = g_sv_cp_fault_cap;
	pcc_byp   = g_sv_pcc_bypassed;
	init_orig = g_sv_init_orig;
	init_sent = g_sv_init_sent;
	svooc_unlock(flags);

	/* Columns 9-13 always describe VOOC. Column 19 identifies the split report.
	 * curr_ok full_ok warm_ok ap_seen req_lvl cp_fault curr_patched full_blocked
	 * warm_cap warm_act warm_orig warm_tgt warm_hi pcc_bypass vphy_warm_act
	 * txbuff_ok init_orig init_sent vphy_warm_cap */
	n += int_str(buf + n, svooc_curr_kp_ok ? 1 : 0);
	buf[n++] = ' ';
	n += int_str(buf + n, svooc_notify_kp_ok ? 1 : 0);
	buf[n++] = ' ';
	n += int_str(buf + n,
		     (svooc_warm_kp_ok || svooc_allow_warm_kp_ok || svooc_vphy_warm_kp_ok) ? 1 : 0);
	buf[n++] = ' ';
	n += int_str(buf + n, atomic_read(&svooc_ap_seen));
	buf[n++] = ' ';
	n += int_str(buf + n, atomic_read(&svooc_req_lvl));
	buf[n++] = ' ';
	n += int_str(buf + n, (int)cp_fault);
	buf[n++] = ' ';
	n += int_str(buf + n, atomic_read(&svooc_curr_patched));
	buf[n++] = ' ';
	n += int_str(buf + n, atomic_read(&svooc_full_blocked));
	buf[n++] = ' ';
	n += int_str(buf + n, w_cap ? 1 : 0);
	buf[n++] = ' ';
	n += int_str(buf + n, READ_ONCE(ws->active) ? 1 : 0);
	buf[n++] = ' ';
	n += int_str(buf + n, READ_ONCE(ws->orig_def));
	buf[n++] = ' ';
	n += int_str(buf + n, w_cap ? READ_ONCE(ws->target_temp) : 0);
	buf[n++] = ' ';
	n += int_str(buf + n, w_cap ? READ_ONCE(ws->over_high) : 0);
	buf[n++] = ' ';
	n += int_str(buf + n, pcc_byp ? 1 : 0);
	buf[n++] = ' ';
	n += int_str(buf + n, vw_act ? 1 : 0);
	buf[n++] = ' ';
	n += int_str(buf + n, svooc_txbuff_kp_ok ? 1 : 0);
	buf[n++] = ' ';
	n += int_str(buf + n, (int)init_orig);
	buf[n++] = ' ';
	n += int_str(buf + n, init_sent ? 1 : 0);
	buf[n++] = ' ';
	n += int_str(buf + n, vw_cap ? 1 : 0);
	buf[n++] = '\n';
	return n;
}

static const struct kernel_param_ops svooc_stat_ops = { .get = svooc_stat_get };
module_param_cb(svooc_stat, &svooc_stat_ops, NULL, 0444);

static void svooc_resolve_range(const char *mod_sym, const char *plain_sym,
				       int max_insns, unsigned long *s_out, unsigned long *e_out)
{
	unsigned long a = warm_sym_addr_mod(mod_sym, plain_sym);

	if (a) {
		int n = warm_fn_insns(a, max_insns);

		*s_out = a;
		*e_out = a + (unsigned long)n * 4;
	}
}

/* 验证目标函数以 x0 (struct oplus_vooc_chip *) 为基址同时访问 nh_off 与 def_off */
static bool svooc_verify_vooc_fn(unsigned long fn, int nh_off, int def_off)
{
	int n_insns = warm_fn_insns(fn, 1024);
	u32 base_mask;
	bool saw_nh = false, saw_def = false;
	int i;

	if (n_insns < 24)
		return false;
	base_mask = warm_scan_base_mask(fn, n_insns);
	for (i = 0; i < n_insns; i++) {
		u32 w = cv_rd32(fn + (unsigned long)i * 4);

		if (a64_is_ldr_w(w) && (base_mask & (1u << a64_rn(w)))) {
			int off = (int)(a64_imm12(w) * 4);

			if (off == nh_off)
				saw_nh = true;
			else if (off == def_off)
				saw_def = true;
			if (saw_nh && saw_def)
				return true;
		}
	}
	return false;
}

static void svooc_init_hooks(void)
{
	unsigned long fn;

	svooc_resolve_range("oplus_chg_v2:oplus_voocphy_interrupt_handler",
			    "oplus_voocphy_interrupt_handler", 2048, &g_sv_intr_s, &g_sv_intr_e);
	svooc_resolve_range("oplus_chg_v2:oplus_voocphy_ibus_check_event_handle",
			    "oplus_voocphy_ibus_check_event_handle", 512, &g_sv_ibus_s, &g_sv_ibus_e);
	svooc_resolve_range("oplus_chg_v2:oplus_voocphy_curr_event_handle",
			    "oplus_voocphy_curr_event_handle", 2560, &g_sv_ceh_s, &g_sv_ceh_e);
	svooc_resolve_range("oplus_chg_v2:oplus_voocphy_safe_event_handle",
			    "oplus_voocphy_safe_event_handle", 256, &g_sv_safe_s, &g_sv_safe_e);

	fn = warm_sym_addr_mod("oplus_chg_v2:oplus_voocphy_ap_event_handle",
			       "oplus_voocphy_ap_event_handle");
	if (fn && svooc_scan_ap_adjust_curr(fn, &g_sv_off_adjust_curr))
		pr_info("acol_charge: svooc adjust_curr=%#x\n", g_sv_off_adjust_curr);

	fn = warm_sym_addr_mod("oplus_chg_v2:oplus_voocphy_set_fastchg_current",
			       "oplus_voocphy_set_fastchg_current");
	if (fn && svooc_scan_set_fastchg_current(fn)) {
		if (cv_register_kprobe_mod(&svooc_reset_kp,
					   "oplus_chg_v2:oplus_voocphy_reset_variables",
					   "oplus_voocphy_reset_variables") == 0) {
			svooc_reset_kp_ok = true;
			if (cv_register_kprobe_mod(&svooc_curr_kp,
						   "oplus_chg_v2:oplus_voocphy_set_fastchg_current",
						   "oplus_voocphy_set_fastchg_current") == 0) {
				svooc_curr_kp_ok = true;
				pr_info("acol_charge: svooc curr @ %px (exp=%#x max=%#x ap=%#x temp=%#x fcl=%#x pcc=%#x pcc_en=%#x atype=%#x)\n",
					svooc_curr_kp.addr, g_sv_off_expect, g_sv_off_max,
					g_sv_off_ap, g_sv_off_temp, g_sv_off_fcl,
					g_sv_off_pcc, g_sv_off_pcc_en,
					g_sv_off_adapter_type);
			} else {
				unregister_kprobe(&svooc_reset_kp);
				svooc_reset_kp_ok = false;
			}
		}
	}

	/* 首次握手 ASK_CURRENT_LEVEL 解锁钩子（依赖 curr/reset、default_curr 交叉校验及 unique tx/cmd 对） */
	if (svooc_curr_kp_ok && svooc_reset_kp_ok && g_sv_off_expect > 4 &&
	    g_sv_off_adapter_type > 0 && g_sv_off_adjust_curr > 0) {
		unsigned long rst_fn = warm_sym_addr_mod(
			"oplus_chg_v2:oplus_voocphy_reset_variables",
			"oplus_voocphy_reset_variables");
		unsigned long tx_fn = warm_sym_addr_mod(
			"oplus_chg_v2:oplus_voocphy_set_txbuff",
			"oplus_voocphy_set_txbuff");

		if (rst_fn && tx_fn && svooc_verify_default_curr(rst_fn, g_sv_off_expect) &&
		    svooc_scan_set_txbuff(tx_fn, &g_sv_off_txbuff, &g_sv_off_ask_cmd)) {
			if (cv_register_kprobe_mod(&svooc_txbuff_kp,
						   "oplus_chg_v2:oplus_voocphy_set_txbuff",
						   "oplus_voocphy_set_txbuff") == 0) {
				svooc_txbuff_kp_ok = true;
				pr_info("acol_charge: svooc txbuff @ %px (tx=%#x cmd=%#x atype=%#x def=%#x adj=%#x)\n",
					svooc_txbuff_kp.addr, g_sv_off_txbuff,
					g_sv_off_ask_cmd, g_sv_off_adapter_type,
					g_sv_off_expect - 4, g_sv_off_adjust_curr);
			}
		}
	}

	fn = warm_sym_addr_mod("oplus_chg_v2:oplus_voocphy_set_status_and_notify_ap",
			       "oplus_voocphy_set_status_and_notify_ap");
	if (fn && svooc_verify_notify_fn(fn)) {
		if (cv_register_kprobe_mod(&svooc_notify_kp,
					   "oplus_chg_v2:oplus_voocphy_set_status_and_notify_ap",
					   "oplus_voocphy_set_status_and_notify_ap") == 0) {
			svooc_notify_kp_ok = true;
			pr_info("acol_charge: svooc notify @ %px (safe=%px..%px)\n",
				svooc_notify_kp.addr, (void *)g_sv_safe_s, (void *)g_sv_safe_e);
		}
	}

	/* 先从 oplus_vooc_{query,get}_temp_range 解码 (nh_off, def_off)，再优先挂周期必执行的
	 * oplus_vooc_check_temp_range（回退 query/get）+ 协同挂冷插电守卫 oplus_vooc_is_allow_fast_chg */
	{
		const char *scan_mod = "oplus_chg_v2:oplus_vooc_query_temp_range";
		const char *scan_plain = "oplus_vooc_query_temp_range";
		bool scanned = false;

		fn = warm_sym_addr_mod(scan_mod, scan_plain);
		if (fn && svooc_scan_vooc_temp_range(fn, &g_vooc_qtr_nh, &g_vooc_qtr_def)) {
			scanned = true;
		} else {
			scan_mod = "oplus_chg_v2:oplus_vooc_get_temp_range";
			scan_plain = "oplus_vooc_get_temp_range";
			fn = warm_sym_addr_mod(scan_mod, scan_plain);
			if (fn && svooc_scan_vooc_temp_range(fn, &g_vooc_qtr_nh, &g_vooc_qtr_def))
				scanned = true;
		}

		if (scanned) {
			unsigned long chk_fn = warm_sym_addr_mod(
				"oplus_chg_v2:oplus_vooc_check_temp_range",
				"oplus_vooc_check_temp_range");
			unsigned long allow_fn = warm_sym_addr_mod(
				"oplus_chg_v2:oplus_vooc_is_allow_fast_chg",
				"oplus_vooc_is_allow_fast_chg");

			if (chk_fn && svooc_verify_vooc_fn(chk_fn, g_vooc_qtr_nh, g_vooc_qtr_def) &&
			    cv_register_kprobe_mod(&svooc_warm_kp,
						   "oplus_chg_v2:oplus_vooc_check_temp_range",
						   "oplus_vooc_check_temp_range") == 0) {
				svooc_warm_kp_ok = true;
				pr_info("acol_charge: svooc warm(check) @ %px (nh=%#x def=%#x)\n",
					svooc_warm_kp.addr, g_vooc_qtr_nh, g_vooc_qtr_def);
			} else if (cv_register_kprobe_mod(&svooc_warm_kp, scan_mod, scan_plain) == 0) {
				svooc_warm_kp_ok = true;
				pr_info("acol_charge: svooc warm(%s) @ %px (nh=%#x def=%#x)\n",
					scan_plain, svooc_warm_kp.addr,
					g_vooc_qtr_nh, g_vooc_qtr_def);
			}

			if (allow_fn && svooc_verify_vooc_fn(allow_fn, g_vooc_qtr_nh, g_vooc_qtr_def) &&
			    cv_register_kprobe_mod(&svooc_allow_warm_kp,
						   "oplus_chg_v2:oplus_vooc_is_allow_fast_chg",
						   "oplus_vooc_is_allow_fast_chg") == 0) {
				svooc_allow_warm_kp_ok = true;
				pr_info("acol_charge: svooc warm(allow) @ %px (nh=%#x def=%#x)\n",
					svooc_allow_warm_kp.addr, g_vooc_qtr_nh, g_vooc_qtr_def);
			}
		}
	}

	/* 协同挂 oplus_voocphy_check_fastchg_real_allow，解除 voocphy 侧独立 440 温区重入拦截 */
	fn = warm_sym_addr_mod("oplus_chg_v2:oplus_voocphy_check_fastchg_real_allow",
			       "oplus_voocphy_check_fastchg_real_allow");
	if (fn && svooc_scan_vphy_real_allow(fn, &g_vphy_ra_nh, &g_vphy_ra_hi)) {
		if (cv_register_kprobe_mod(&svooc_vphy_warm_kp,
					   "oplus_chg_v2:oplus_voocphy_check_fastchg_real_allow",
					   "oplus_voocphy_check_fastchg_real_allow") == 0) {
			svooc_vphy_warm_kp_ok = true;
			pr_info("acol_charge: svooc vphy_warm @ %px (nh=%#x hi=%#x)\n",
				svooc_vphy_warm_kp.addr, g_vphy_ra_nh, g_vphy_ra_hi);
		}
	}
}

/* ============================================================================
 * 钩子 F：电量计芯片原始温度 T_FG 只读监测（oplus_mms_gauge_real_temp）
 *
 * 严格纯只读（绝不改写寄存器、绝不屏蔽 TFG_VOTER）：
 * 在 oplus_mms_gauge_real_temp 调用 oplus_gauge_get_batt_temperature 后紧随的
 * `str wRt, [xRn]` 处挂单点 kprobe，捕获保护板电量计 IC 原始温度（0.1°C）导出至
 * 只读参数 tfg_stat（ok temp01 seq），供用户态在 72–76°C 提前平滑回撤电流，
 * 避免高功率快充（UFCS/PPS/SVOOC）冲破原厂 80.0°C TFG_VOTER 硬断 5V。
 * ============================================================================ */

static bool     tfg_kp_ok;
static u32      g_tfg_str_off;
static u32      g_tfg_reg;
static u32      g_tfg_expect_insn;
static atomic_t g_tfg_temp01 = ATOMIC_INIT(0);
static atomic_t g_tfg_seq    = ATOMIC_INIT(0);

static bool tfg_scan_real_temp(unsigned long fn)
{
	const u32 *code = (const u32 *)fn;
	int n = warm_fn_insns(fn, 64);
	int bl_cnt = 0;
	int i, j;

	if (n < 12)
		return false;

	for (i = 0; i < n; i++) {
		if ((code[i] & 0xFC000000u) == 0x94000000u) {
			bl_cnt++;
			if (bl_cnt == 2) {
				for (j = i + 1; j < n && j <= i + 8; j++) {
					u32 insn = code[j];
					/* str wRt, [xRn, #0] */
					if ((insn & 0xFFFFFC00u) == 0xB9000000u) {
						u32 rt = insn & 0x1Fu;
						u32 rn = (insn >> 5) & 0x1Fu;
						if (rt < 31 && rn < 31) {
							g_tfg_str_off = (u32)j * 4u;
							g_tfg_reg = rt;
							g_tfg_expect_insn = insn;
							return true;
						}
					}
				}
				return false;
			}
		}
	}
	return false;
}

static int tfg_pre(struct kprobe *kp, struct pt_regs *regs)
{
	int t = (int)(s32)regs->regs[g_tfg_reg];

	if (t >= -400 && t <= 1500) {
		atomic_set(&g_tfg_temp01, t);
		atomic_inc(&g_tfg_seq);
	}
	return 0;
}

static struct kprobe tfg_kp = { .pre_handler = tfg_pre };

static int tfg_stat_get(char *buf, const struct kernel_param *kp)
{
	int n = 0;

	/* 3列：ok temp01 seq */
	n += int_str(buf + n, tfg_kp_ok ? 1 : 0);
	buf[n++] = ' ';
	n += int_str(buf + n, atomic_read(&g_tfg_temp01));
	buf[n++] = ' ';
	n += int_str(buf + n, atomic_read(&g_tfg_seq) & 0x7FFFFFFF);
	buf[n++] = '\n';
	return n;
}

static const struct kernel_param_ops tfg_stat_ops = { .get = tfg_stat_get };
module_param_cb(tfg_stat, &tfg_stat_ops, NULL, 0444);

static void tfg_init_hook(void)
{
	unsigned long fn = warm_sym_addr_mod("oplus_chg_v2:oplus_mms_gauge_real_temp",
					     "oplus_mms_gauge_real_temp");
	int ret;

	if (!fn || !tfg_scan_real_temp(fn)) {
		pr_warn("acol_charge: tfg 跨版本指纹未匹配，跳过只读 T_FG 监测\n");
		return;
	}
	tfg_kp.symbol_name = NULL;
	tfg_kp.offset = 0;
	tfg_kp.addr = (kprobe_opcode_t *)(fn + (unsigned long)g_tfg_str_off);
	ret = register_kprobe(&tfg_kp);
	if (ret == 0) {
		if ((u32)tfg_kp.opcode != g_tfg_expect_insn) {
			unregister_kprobe(&tfg_kp);
			pr_warn("acol_charge: tfg opcode mismatch (%#x != %#x), unregistered\n",
				(u32)tfg_kp.opcode, g_tfg_expect_insn);
			return;
		}
		tfg_kp_ok = true;
		pr_info("acol_charge: tfg readonly kprobe @ %px (+%#x, w%u)\n",
			tfg_kp.addr, g_tfg_str_off, g_tfg_reg);
	} else {
		pr_warn("acol_charge: register_kprobe(tfg) -> %d\n", ret);
	}
}

static void acol_unregister_ap_warm(void)
{
	if (svooc_warm_kp_ok) {
		unregister_kprobe(&svooc_warm_kp);
		svooc_warm_kp_ok = false;
	}
	if (svooc_allow_warm_kp_ok) {
		unregister_kprobe(&svooc_allow_warm_kp);
		svooc_allow_warm_kp_ok = false;
	}
	if (svooc_vphy_warm_kp_ok) {
		unregister_kprobe(&svooc_vphy_warm_kp);
		svooc_vphy_warm_kp_ok = false;
	}
}

/* Group G. Only an explicitly requested third-party PPS session may register
 * this extension. Derive both adjacent offsets from one monitor-work match. */
#define PPS_IBAT_TARGET_2S 6400
#define PPS_IBAT_TARGET_1S 11400

/* 识别写通用目的寄存器的 ARM64 序言指令（严格排除 STR/STP/PRFM/CMP/CMN/TST/CCMP/分支/提示/SIMD） */
static inline bool a64_clobbers_regs(u32 w, u32 *r1, u32 *r2)
{
	*r1 = 31u;
	*r2 = 31u;

	if ((w & 0x1C000000u) == 0x10000000u) {
		*r1 = a64_rd(w);
		return *r1 < 31u;
	}
	if ((w & 0x0E000000u) == 0x0A000000u) {
		if ((w & 0x1FE00C00u) == 0x1A400000u)
			return false;
		*r1 = a64_rd(w);
		return *r1 < 31u;
	}
	if ((w & 0x3F000000u) == 0x18000000u) {
		*r1 = a64_rd(w);
		return *r1 < 31u;
	}
	if ((w & 0x3E400000u) == 0x28400000u) {
		*r1 = a64_rd(w);
		*r2 = (w >> 10) & 0x1Fu;
		return *r1 < 31u || *r2 < 31u;
	}
	if ((w & 0x3E000000u) == 0x38000000u &&
	    ((w >> 22) & 3u) != 0u &&
	    (w & 0xFEC00000u) != 0xF8800000u) {
		*r1 = a64_rd(w);
		return *r1 < 31u;
	}
	return false;
}

static bool pps_ibat_scan_monitor_work(unsigned long fn, int *third_off_out, int *oplus_off_out)
{
	bool reg_valid[32] = { false };
	int reg_delta[32] = { 0 };
	bool saw_pac = a64_is_pac_entry(cv_rd32(fn));
	int n_insns = warm_fn_insns(fn, WARM_SCAN_MAX_INSNS);
	int i, j, k, hits = 0;
	int found_third = 0, found_oplus = 0;

	if (n_insns < 16)
		return false;

	reg_valid[0] = true;
	reg_delta[0] = 0;
	for (i = 0; i < 24 && i < n_insns; i++) {
		u32 w = cv_rd32(fn + (unsigned long)i * 4);

		if (i > 0 && a64_is_pac_entry(w)) {
			if (!saw_pac && i <= 12) {
				saw_pac = true;
				continue;
			}
			break;
		}
		if (a64_is_branch(w))
			break;
		if ((w & 0xFFE0FFE0u) == 0xAA0003E0u) {
			u32 rd = a64_rd(w), rm = a64_rm(w);

			if (rd < 31u) {
				if (rm < 31u && reg_valid[rm]) {
					reg_valid[rd] = true;
					reg_delta[rd] = reg_delta[rm];
				} else {
					reg_valid[rd] = false;
				}
			}
		} else if ((w & 0xFFC00000u) == 0xD1000000u) {
			u32 rd = a64_rd(w), rn = a64_rn(w);
			int imm = (int)a64_imm12(w);

			if (rd < 31u) {
				if (rn < 31u && reg_valid[rn] && imm >= 0x40) {
					reg_valid[rd] = true;
					reg_delta[rd] = reg_delta[rn] - imm;
				} else {
					reg_valid[rd] = false;
				}
			}
		} else {
			u32 c1, c2;

			if (a64_clobbers_regs(w, &c1, &c2)) {
				if (c1 < 31u)
					reg_valid[c1] = false;
				if (c2 < 31u)
					reg_valid[c2] = false;
			}
		}
	}

	{
		bool saw_call = false;

		for (i = 0; i < 3 && i < n_insns; i++) {
			u32 w = cv_rd32(fn + (unsigned long)i * 4);

			if ((w & 0xFC000000u) == 0x94000000u || (w & 0xFFFFFC1Fu) == 0xD63F0000u)
				saw_call = true;
		}
	for (i = 3; i < n_insns - 2; i++) {
		u32 ins = cv_rd32(fn + (unsigned long)i * 4);
		u32 neg, cmp_i, csel;
		u32 rt, rn, rm, neg_rd, cond, ca, cb;
		bool has_a = false, has_b = false, has_cmp8 = false;
		int oa = 0, ob = 0, ot, oo, wt, wo, lo;

		if ((ins & 0xFC000000u) == 0x94000000u || (ins & 0xFFFFFC1Fu) == 0xD63F0000u)
			saw_call = true;

		/* ldr wRt, [xRn, xRm] (64-bit unshifted register offset) */
		if ((ins & 0xFFE0FC00u) != 0xB8606800u)
			continue;
		rt = a64_rd(ins);
		rn = a64_rn(ins);
		rm = a64_rm(ins);
		if (rn >= 31u || !reg_valid[rn] || (saw_call && rn < 19u))
			continue;

		/* neg wNegRd, wRt (sub wNegRd, wzr, wRt) */
		neg = cv_rd32(fn + (unsigned long)(i + 1) * 4);
		if ((neg & 0xFFE0FC00u) != 0x4B000000u ||
		    a64_rn(neg) != 31u || a64_rm(neg) != rt)
			continue;
		neg_rd = a64_rd(neg);

		/* cmp wX, wNegRd */
		cmp_i = cv_rd32(fn + (unsigned long)(i + 2) * 4);
		if ((cmp_i & 0xFFE0FC1Fu) != 0x6B00001Fu || a64_rm(cmp_i) != neg_rd)
			continue;

		/* csel xRm, xCa, xCb, eq/ne */
		csel = cv_rd32(fn + (unsigned long)(i - 1) * 4);
		if ((csel & 0xFFE00C00u) != 0x9A800000u || a64_rd(csel) != rm)
			continue;
		cond = (csel >> 12) & 0xFu;
		if (cond != 0u && cond != 1u)
			continue;
		ca = a64_rn(csel);
		cb = a64_rm(csel);

		lo = i > 7 ? i - 7 : 0;
		for (j = lo; j < i - 1; j++) {
			u32 mv = cv_rd32(fn + (unsigned long)j * 4);

			if ((mv & 0xFFE00000u) == 0x52800000u) {
				u32 r = a64_rd(mv);
				int imm = (int)((mv >> 5) & 0xFFFFu);

				if (r == ca) {
					oa = imm;
					has_a = true;
				}
				if (r == cb) {
					ob = imm;
					has_b = true;
				}
			}
		}
		if (!has_a || !has_b || (oa - ob != 4 && ob - oa != 4))
			continue;

		for (k = i + 3; k < n_insns && k < i + 12; k++) {
			u32 c8 = cv_rd32(fn + (unsigned long)k * 4);

			if ((c8 & 0xFFFFFC1Fu) == 0x7100201Fu) {
				has_cmp8 = true;
				break;
			}
		}
		if (!has_cmp8)
			continue;

		ot = (cond == 0u) ? oa : ob;
		oo = (cond == 0u) ? ob : oa;
		wt = reg_delta[rn] + ot;
		wo = reg_delta[rn] + oo;
		if (wt < 0x100 || wt >= 0x4000 || (wt & 3) ||
		    wo < 0x100 || wo >= 0x4000 || (wo & 3))
			continue;

		found_third = wt;
		found_oplus = wo;
		hits++;
		if (hits > 1)
			return false;
	}
	}

	if (hits != 1)
		return false;
	*third_off_out = found_third;
	*oplus_off_out = found_oplus;
	return true;
}

static struct {
	int third_off, oplus_off, target, patched;
	s32 *third, *oplus;
	s32 original, neighbor;
	bool ready, dedicated, active, poisoned;
} pps_ocp;
static atomic_t pps_ocp_lock = ATOMIC_INIT(0);

static bool pps_ibat_eligible(int original, int target)
{
	return (target == PPS_IBAT_TARGET_2S && original >= 3500 && original <= 5000) ||
	       (target == PPS_IBAT_TARGET_1S && original >= 6500 && original <= 8500);
}

/* Restore only a value still owned by this session. A driver reset to the
 * original value is already clean. Never overwrite an unrelated change. */
static void pps_ibat_restore_locked(void)
{
	enum acol_result result;

	if (!pps_ocp.active)
		return;
	result = acol_release_word((u32 *)pps_ocp.third, pps_ocp.target, pps_ocp.original);
	if (result == ACOL_RESTORED)
		atomic_inc(&acol_restored);
	else if (result == ACOL_REPLACED)
		atomic_inc(&acol_replaced);
	else
		atomic_inc(&acol_skipped);
	pps_ocp.active = false;
}

static void pps_ibat_set(int target)
{
	unsigned long flags;

	cv_irq_lock(&pps_ocp_lock, &flags);
	if (target != pps_ocp.target) {
		pps_ibat_restore_locked();
		/* A new request must capture and validate a live work object again. */
		pps_ocp.third = pps_ocp.oplus = NULL;
		pps_ocp.original = pps_ocp.neighbor = 0;
		WRITE_ONCE(pps_ocp.target, target);
	}
	cv_irq_unlock(&pps_ocp_lock, flags);
}

static void pps_ibat_update_locked(s32 *third, s32 *oplus, int target)
{
	s32 orig, neighbor;

	if (pps_ocp.third && (pps_ocp.third != third || pps_ocp.oplus != oplus)) {
		/* A different work object cannot establish ownership of the old one. */
		if (pps_ocp.active)
			atomic_inc(&acol_skipped);
		pps_ocp.active = false;
		pps_ocp.poisoned = true;
		return;
	}
	orig = READ_ONCE(*third);
	neighbor = READ_ONCE(*oplus);
	if (!pps_ocp.third) {
		if (orig < 3000 || orig > 18000 || neighbor < orig || neighbor > 18000)
			return;
		pps_ocp.third = third;
		pps_ocp.oplus = oplus;
		pps_ocp.original = orig;
		pps_ocp.neighbor = neighbor;
	}
	if (neighbor != pps_ocp.neighbor ||
	    (orig != pps_ocp.original && !(pps_ocp.active && orig == target))) {
		pps_ibat_restore_locked();
		pps_ocp.poisoned = true;
		return;
	}
	if (orig == pps_ocp.original && pps_ibat_eligible(orig, target)) {
		if (cmpxchg(third, orig, target) != orig) {
			pps_ocp.active = false;
			pps_ocp.poisoned = true;
			return;
		}
		pps_ocp.active = true;
		pps_ocp.patched++;
	}
}

static void pps_ibat_handle(unsigned long base)
{
	unsigned long flags;
	s32 *third, *oplus;
	int target;

	if (!READ_ONCE(pps_ocp.target) || !kaddr_valid(base) || (base & 7))
		return;
	cv_irq_lock(&pps_ocp_lock, &flags);
	target = pps_ocp.target;
	if (!target || !pps_ocp.ready || pps_ocp.poisoned)
		goto out;
	third = (s32 *)(base + pps_ocp.third_off);
	oplus = (s32 *)(base + pps_ocp.oplus_off);
	if (!kaddr_valid((unsigned long)third) || !kaddr_valid((unsigned long)oplus))
		goto out;
	pps_ibat_update_locked(third, oplus, target);
out:
	cv_irq_unlock(&pps_ocp_lock, flags);
}

static int pps_ibat_pre(struct kprobe *kp, struct pt_regs *regs)
{
	pps_ibat_handle((unsigned long)regs->regs[0]);
	return 0;
}

static struct kprobe pps_ibat_kp = { .pre_handler = pps_ibat_pre };

static void pps_ibat_init_hook(void)
{
	if (!acol_monitor || !pps_ibat_scan_monitor_work(acol_monitor,
	    &pps_ocp.third_off, &pps_ocp.oplus_off))
		return;
	if (!warm_pps_on_monitor_work) {
		if (cv_register_kprobe_mod(&pps_ibat_kp, "oplus_chg_v2:oplus_pps_monitor_work", NULL))
			return;
		pps_ocp.dedicated = true;
	}
	pps_ocp.ready = true;
}

/* scan_ok captured active orig_ma live_ma target_ma canary patches */
static int pps_unlock_stat_get(char *buf, const struct kernel_param *kp)
{
	unsigned long flags;
	int live = 0, n;
	bool fault;

	cv_irq_lock(&pps_ocp_lock, &flags);
	fault = pps_ocp.poisoned;
	if (pps_ocp.ready && pps_ocp.target && pps_ocp.third && !fault) {
		live = READ_ONCE(*pps_ocp.third);
		fault = READ_ONCE(*pps_ocp.oplus) != pps_ocp.neighbor ||
			(live != pps_ocp.original && !(pps_ocp.active && live == pps_ocp.target));
	}
	n = scnprintf(buf, PAGE_SIZE, "%d %d %d %d %d %d %d %d\n",
		pps_ocp.ready, !!pps_ocp.third, pps_ocp.active, pps_ocp.original,
		live, pps_ocp.target, fault, pps_ocp.patched);
	cv_irq_unlock(&pps_ocp_lock, flags);
	return n;
}
static const struct kernel_param_ops pps_unlock_stat_ops = { .get = pps_unlock_stat_get };
module_param_cb(pps_unlock_stat, &pps_unlock_stat_ops, NULL, 0400);

static void acol_unregister(void)
{
	unsigned long sv_flags;

	WRITE_ONCE(full_hook, false);
	WRITE_ONCE(ladder_hook, 0);
	WRITE_ONCE(warm_hook, 0);
	WRITE_ONCE(pdo_hook, false);
	WRITE_ONCE(svooc_full_hook, false);
	WRITE_ONCE(svooc_warm_hook, 0);
	WRITE_ONCE(svooc_ibus_ma, 0);
	WRITE_ONCE(svooc_init_cap_ma, 0);

	/* 先反注册全部 kprobe，确保没有在途回调会在 restore 之后把改写值再写回去 */
	if (tfg_kp_ok) {
		unregister_kprobe(&tfg_kp);
		tfg_kp_ok = false;
	}
	if (svooc_txbuff_kp_ok) {
		unregister_kprobe(&svooc_txbuff_kp);
		svooc_txbuff_kp_ok = false;
	}
	if (svooc_curr_kp_ok) {
		unregister_kprobe(&svooc_curr_kp);
		svooc_curr_kp_ok = false;
	}
	if (svooc_notify_kp_ok) {
		unregister_kprobe(&svooc_notify_kp);
		svooc_notify_kp_ok = false;
	}
	if (svooc_reset_kp_ok) {
		unregister_kprobe(&svooc_reset_kp);
		svooc_reset_kp_ok = false;
	}
	acol_unregister_ap_warm();
	svooc_lock(&sv_flags);
	svooc_restore_state_locked();
	svooc_unlock(sv_flags);

	if (pdo_kp_ok) {
		unregister_kprobe(&pdo_err_kp);
		pdo_kp_ok = false;
	}
	if (warm_ufcs_mon_ok) {
		unregister_kprobe(&warm_ufcs_mon_kp);
		warm_ufcs_mon_ok = false;
	}
	if (warm_ufcs_gw_ok) {
		unregister_kprobe(&warm_ufcs_gw_kp);
		warm_ufcs_gw_ok = false;
	}
	if (pps_ocp.dedicated) {
		unregister_kprobe(&pps_ibat_kp);
		pps_ocp.dedicated = false;
	}
	if (warm_pps_mon_ok) {
		unregister_kprobe(&warm_pps_mon_kp);
		warm_pps_mon_ok = false;
		warm_pps_on_monitor_work = false;
	}
	if (warm_pps_ac_ok) {
		unregister_kprobe(&warm_pps_ac_kp);
		warm_pps_ac_ok = false;
	}
	pps_ibat_set(0);
	WRITE_ONCE(pps_ocp.ready, false);
	warm_restore_all();

	if (puc_kp_ok) {
		unregister_kprobe(&puc_kp);
		puc_kp_ok = false;
	}
	puc_restore_all();

	if (vote_kp_ok) {
		unregister_kprobe(&vote_kp);
		vote_kp_ok = false;
	}
	pr_info("acol_charge: unloaded (full=%d/%d puc=%d/%d warm=%d/%d pdo=%d/%d svooc=%d/%d)\n",
		atomic_read(&full_seen), atomic_read(&full_blocked),
		atomic_read(&puc_calls), atomic_read(&puc_patch),
		atomic_read(&warm_calls), atomic_read(&warm_patched),
		atomic_read(&pdo_hits), atomic_read(&pdo_recovered),
		atomic_read(&svooc_curr_patched), atomic_read(&svooc_full_blocked));
}
