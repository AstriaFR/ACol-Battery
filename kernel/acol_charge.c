// SPDX-License-Identifier: GPL-2.0-only
/* ACol charge helper ABI 1. One owner, one protocol, one registration per load. */
#include <linux/module.h>
#include <linux/workqueue.h>
#include <linux/mutex.h>
#include <linux/timekeeping.h>

static int acol_proto;
static unsigned long acol_monitor;
static atomic_t acol_restored = ATOMIC_INIT(0), acol_skipped = ATOMIC_INIT(0);
/* A verified replacement by the driver is distinct from an unresolved write. */
static atomic_t acol_replaced = ATOMIC_INIT(0);
#include "hooks.h"

#define CORE_CURRENT 1
#define CORE_FULL 2
#define WARM 4
#define EXTRA 8
#define TFG 16
#define ABI 1
static char owner[33];
module_param_string(owner, owner, sizeof(owner), 0400);
static DEFINE_MUTEX(session_lock);
static bool ready, retired;
static u64 expires;
static void timeout(struct work_struct *work);
static DECLARE_DELAYED_WORK(expiry, timeout);

static unsigned int capabilities(void)
{
	unsigned int mask = 0;

	if (!acol_proto)
		return 0;
	if (acol_proto == 14) {
		if (!atomic_read(&svooc_poisoned)) {
			if (svooc_curr_kp_ok && svooc_reset_kp_ok && g_sv_off_adapter_type > 0)
				mask |= CORE_CURRENT;
			if (svooc_notify_kp_ok && vote_kp_ok && g_sv_safe_s && g_sv_safe_e > g_sv_safe_s)
				mask |= CORE_FULL;
		}
		if ((svooc_warm_kp_ok || svooc_allow_warm_kp_ok) && svooc_vphy_warm_kp_ok &&
		    !READ_ONCE(warm_slots[WARM_SLOT_VOOC].poisoned) &&
		    !READ_ONCE(warm_slots[WARM_SLOT_VPHY].poisoned))
			mask |= WARM;
		if (svooc_txbuff_kp_ok)
			mask |= EXTRA;
	} else {
		if (puc_kp_ok && acol_monitor && !atomic_read(&puc_poisoned))
			mask |= CORE_CURRENT;
		if (vote_kp_ok)
			mask |= CORE_FULL;
		if (acol_proto == 8 && (warm_pps_mon_ok || warm_pps_ac_ok) &&
		    !READ_ONCE(warm_slots[WARM_SLOT_PPS].poisoned))
			mask |= WARM;
		if (acol_proto == 15 && (warm_ufcs_mon_ok || warm_ufcs_gw_ok) &&
		    !READ_ONCE(warm_slots[WARM_SLOT_UFCS].poisoned))
			mask |= WARM;
		if ((acol_proto == 15 && pdo_kp_ok) ||
		    (acol_proto == 8 && pps_ocp.ready && !READ_ONCE(pps_ocp.poisoned)))
			mask |= EXTRA;
	}
	return mask | (tfg_kp_ok ? TFG : 0);
}

static void observe(int proto)
{
	acol_proto = proto;
	vote_kp_ok = !cv_register_kprobe_mod(&vote_kp, "oplus_chg_v2:vote", NULL);
	if (proto == 14) {
		svooc_init_hooks();
		if (!(capabilities() & WARM))
			acol_unregister_ap_warm();
	} else {
		acol_monitor = warm_sym_addr_mod(proto == 8 ?
			"oplus_chg_v2:oplus_pps_monitor_work" :
			"oplus_chg_v2:oplus_ufcs_monitor_work", NULL);
		if (acol_monitor && !cv_resolve_puc() && g_puc_addr) {
			puc_kp.symbol_name = NULL;
			puc_kp.addr = (kprobe_opcode_t *)g_puc_addr;
			if (!register_kprobe(&puc_kp)) {
				puc_kp_ok = true;
				if (!puc_entry_ok((u32)puc_kp.opcode))
					puc_poison("entry prologue mismatch");
			}
		}
		warm_init_hooks();
		if (proto == 15)
			pdo_init_hook();
	}
	tfg_init_hook();
}

static void stop_session(void)
{
	retired = true;
	if (acol_proto) {
		acol_unregister();
		if (atomic_read(&acol_replaced))
			pr_info("acol_charge: left %d externally changed value(s) intact\n",
				atomic_read(&acol_replaced));
	}
	acol_proto = 0;
	expires = 0;
}

static void timeout(struct work_struct *work)
{
	mutex_lock(&session_lock);
	if (expires && ktime_get_boottime_ns() >= expires)
		stop_session();
	else if (expires)
		schedule_delayed_work(&expiry, HZ);
	mutex_unlock(&session_lock);
}

/* ctl = protocol,full,ladder,vbat,warm,pdo,ap_current,aux.
 * aux: AP initial cap or PPS battery OCP target. "8 55" opts into the
 * optional PPS probe, without enabling writes. Bare 0 retires the instance. */
static int command(const char *value, const struct kernel_param *kp)
{
	int p, active, mode, mv, warm, pdo, ma, init, ret = -EINVAL;
	unsigned int mask;
	char extra, text[16];

	mutex_lock(&session_lock);
	if (!ready)
		goto out;
	if (!kstrtoint(value, 10, &p) && !p) {
		stop_session();
		ret = 0;
		goto out;
	}
	if (retired || atomic_read(&acol_skipped))
		goto out;
	if (!acol_proto) {
		if (sysfs_streq(value, "8 55")) {
			observe(8);
			pps_ibat_init_hook();
		} else {
			if (kstrtoint(value, 10, &p) || (p != 8 && p != 14 && p != 15))
				goto out;
			observe(p);
		}
		expires = ktime_get_boottime_ns() + 12ULL * NSEC_PER_SEC;
		schedule_delayed_work(&expiry, HZ);
		ret = 0;
		goto out;
	}
	if (ktime_get_boottime_ns() >= expires) {
		stop_session();
		goto out;
	}
	mask = capabilities();
	if (sscanf(value, "%d %d %d %d %d %d %d %d %c", &p, &active, &mode,
	    &mv, &warm, &pdo, &ma, &init, &extra) != 8 ||
	    p != acol_proto || (mask & 3) != 3 ||
	    (unsigned int)active > 1 || (unsigned int)warm > 1 || (unsigned int)pdo > 1 ||
	    (warm && !(mask & WARM)) || ((pdo || init) && !(mask & EXTRA)) ||
	    (pdo && (p != 15 || !active)) || (mode && (p == 14 || !active)) ||
	    mode < 0 || mode > (p == 15 ? 2 : 1) || mv < 4400 || mv > 4590 ||
	    (ma && p != 14) || !svooc_ma_valid(ma) || ma % 100 ||
	    (p == 14 && (active != !!ma || !svooc_ma_valid(init) || init % 100 || (init && (active || warm)))) ||
	    (p == 15 && init) ||
	    (p == 8 && init && (!active || (init != PPS_IBAT_TARGET_1S && init != PPS_IBAT_TARGET_2S) ||
	     (pps_ocp.target && pps_ocp.target != init))))
		goto out;

	if (p == 14) {
		if (svooc_warm_hook != warm && svooc_warm_hook_set(warm ? "1" : "0", NULL))
			goto fail;
		snprintf(text, sizeof(text), "%d", ma);
		if (svooc_ibus_set(text, NULL))
			goto fail;
		WRITE_ONCE(svooc_init_cap_ma, init);
		WRITE_ONCE(svooc_full_hook, !!active);
	} else {
		if (warm_hook != warm && warm_hook_set(warm ? "1" : "0", NULL))
			goto fail;
		if (mv != ladder_vbat && ladder_hook)
			puc_hook_set("0", NULL);
		WRITE_ONCE(ladder_vbat, mv);
		if (mode != ladder_hook && puc_hook_set(mode == 2 ? "2" : mode ? "1" : "0", NULL))
			goto fail;
		if (p == 8)
			pps_ibat_set(init);
		WRITE_ONCE(pdo_hook, !!pdo);
		WRITE_ONCE(full_hook, !!active);
	}
	if (atomic_read(&acol_skipped))
		goto fail;
	expires = ktime_get_boottime_ns() + 12ULL * NSEC_PER_SEC;
	ret = 0;
	goto out;
fail:
	stop_session();
out:
	mutex_unlock(&session_lock);
	return ret;
}

static int state(char *buf, const struct kernel_param *kp)
{
	int n;

	mutex_lock(&session_lock);
	n = scnprintf(buf, PAGE_SIZE, "%d %d %u %d %d %d %d %d %d %d %d %d %d\n",
		ABI, acol_proto, capabilities(), full_hook || svooc_full_hook,
		ladder_hook, ladder_vbat, warm_hook || svooc_warm_hook, pdo_hook,
		svooc_ibus_ma, acol_proto == 8 ? pps_ocp.target : svooc_init_cap_ma, atomic_read(&acol_restored),
		atomic_read(&acol_skipped), retired);
	mutex_unlock(&session_lock);
	return n;
}
static const struct kernel_param_ops control_ops = { .set = command, .get = state };
module_param_cb(control, &control_ops, NULL, 0600);

static int __init acol_init(void)
{
	if (strlen(owner) != 32 || strspn(owner, "0123456789abcdef") != 32)
		return -EINVAL;
	ready = true;
	return 0;
}

static void __exit acol_exit(void)
{
	cancel_delayed_work_sync(&expiry);
	mutex_lock(&session_lock);
	ready = false;
	stop_session();
	mutex_unlock(&session_lock);
}

module_init(acol_init);
module_exit(acol_exit);
MODULE_LICENSE("GPL");
MODULE_DESCRIPTION("ACol OPLUS charge controller, ABI 1");
MODULE_INFO(acol_abi, "1");
MODULE_INFO(acol_pps55, "1");
