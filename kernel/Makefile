# SPDX-License-Identifier: GPL-2.0-only
ifneq ($(KERNELRELEASE),)
obj-m := acol_charge.o
else
LLVM ?= 1
.PHONY: all
all:
	python3 bundle.py --build "$(KDIR)" "$(LLVM)"
endif
