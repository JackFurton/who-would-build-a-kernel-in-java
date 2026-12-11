BUILD := build
DUKEC_TARGET := compiler/build/install/dukec/bin/dukec
DUKEC := $(DUKEC_TARGET)
JSC   := compiler/build/install/dukec/bin/jsc

# v11.x-binary. Bump deliberately: the Limine protocol changes between majors.
LIMINE_REPO := https://github.com/Limine-Bootloader/limine.git
LIMINE_REV  := 5be26a73d7b7b4d4477d18be94e1d16e615adf56

OVMF ?= $(firstword $(wildcard \
	/opt/homebrew/share/qemu/edk2-x86_64-code.fd \
	/usr/local/share/qemu/edk2-x86_64-code.fd \
	/usr/share/OVMF/OVMF_CODE_4M.fd \
	/usr/share/OVMF/OVMF_CODE.fd \
	/usr/share/qemu/OVMF.fd))
export OVMF

ifeq ($(OS),Windows_NT)
# Make runs a line with no shell syntax in it itself, and Windows can't start a script that way.
SCRIPT := bash
DUKEC_TARGET := compiler/build/install/dukec/bin/dukec.bat
DUKEC := compiler\build\install\dukec\bin\dukec.bat
PATH_SEPARATOR := ;
else
PATH_SEPARATOR := :
endif

# make run forwards this host port to the guest's 80, for httpd. QEMU won't start if it's taken.
HTTP_PORT ?= 8080

rwildcard = $(wildcard $1$2) $(foreach d,$(filter %/,$(wildcard $1*/)),$(call rwildcard,$(d),$2))
KERNEL_SRCS   := $(call rwildcard,kernel/src/,*.java)
# JavaScript modules: jsc translates them to Java under build/jsgen, and the kernel compiles that as
# one more source root. dukec includes duke/js/gen by default, so nothing refers to the generated code.
JS_SRCS       := $(wildcard kernel/js/*.js)
# Keep in sync with tools/Harness.java and CompilerTest. javac's default string concatenation is
# invokedynamic; inline makes it plain StringBuilder calls the compiler can handle.
KERNEL_JAVAC  := javac --system none -XDstringConcat=inline
COMPILER_SRCS := $(call rwildcard,compiler/src/main/,*.java) compiler/build.gradle.kts

.PHONY: all compiler run debug test unit-test boot-test conformance conformance-gc panic-tests ktest shell-test js-test user-test c-test busybox-test disasm clean

all: $(BUILD)/esp/boot/kernel.elf

compiler: $(DUKEC_TARGET)

$(DUKEC_TARGET): $(COMPILER_SRCS)
	$(SCRIPT) ./gradlew -q :compiler:installDist
	touch $@

$(BUILD)/jsgen.stamp: $(JS_SRCS) $(DUKEC_TARGET)
	rm -rf $(BUILD)/jsgen
	$(SCRIPT) $(JSC) --java $(BUILD)/jsgen $(JS_SRCS)
	touch $@

$(BUILD)/kclasses.stamp: $(KERNEL_SRCS) $(BUILD)/jsgen.stamp
	rm -rf $(BUILD)/kclasses
	$(KERNEL_JAVAC) --module-source-path "java.base=kernel/src$(PATH_SEPARATOR)$(BUILD)/jsgen" -d $(BUILD)/kclasses \
		$(KERNEL_SRCS) $(call rwildcard,$(BUILD)/jsgen/,*.java)
	touch $@

$(BUILD)/kernel.elf: $(DUKEC_TARGET) $(BUILD)/kclasses.stamp
	$(DUKEC) --classes $(BUILD)/kclasses --entry duke/kernel/Kernel.main --output $@ --map $(BUILD)/kernel.map

$(BUILD)/limine/BOOTX64.EFI:
	rm -rf $(BUILD)/limine
	git init -q $(BUILD)/limine
	git -C $(BUILD)/limine fetch -q --depth=1 $(LIMINE_REPO) $(LIMINE_REV)
	git -C $(BUILD)/limine checkout -q FETCH_HEAD

$(BUILD)/esp/boot/kernel.elf: $(BUILD)/kernel.elf $(BUILD)/limine/BOOTX64.EFI boot/limine.conf
	$(SCRIPT) tools/make-esp.sh $(BUILD)/esp $(BUILD)/limine/BOOTX64.EFI boot/limine.conf $(BUILD)/kernel.elf

# The sample disk shell-test uses, so run and httpd have files, and /bin/busybox once
# busybox-test has built it. Building it here would make run need Docker.
BUSYBOX := $(wildcard $(BUILD)/busybox/busybox)
$(BUILD)/sample.img: tools/FatImage.java $(BUSYBOX)
	@mkdir -p $(BUILD)
	java tools/FatImage.java $@ $(if $(BUSYBOX),bin/busybox=$(BUSYBOX))

run: all $(BUILD)/sample.img
	$(SCRIPT) tools/qemu.sh $(BUILD)/esp -serial mon:stdio \
		-drive if=none,id=disk,format=raw,snapshot=on,file=$(BUILD)/sample.img -device virtio-blk-pci,drive=disk \
		-netdev user,id=net0,hostfwd=tcp:127.0.0.1:$(HTTP_PORT)-:80 -device virtio-net-pci,netdev=net0

# Waits at reset for a debugger on :1234 (tools/debug.gdb or tools/debug.lldb).
debug: all
	$(SCRIPT) tools/qemu.sh $(BUILD)/esp -serial mon:stdio -s -S

test: unit-test js-test boot-test conformance panic-tests ktest shell-test user-test c-test busybox-test

unit-test:
	$(SCRIPT) ./gradlew -q :compiler:test

boot-test: all
	$(SCRIPT) tools/boot-test.sh $(BUILD)/esp $(BUILD)/serial.log DUKE-BOOT-OK

conformance: $(DUKEC_TARGET) $(BUILD)/limine/BOOTX64.EFI
	java tools/Conformance.java

# The suite again with a collection every GC_STRESS allocations: missing stack-map slots show up
# as wrong results or a GC panic.
GC_STRESS ?= 1
# The GC-stress run is the suite's slowest by far, so it boots this many kernels at once.
CONFORMANCE_SHARDS ?= 4
conformance-gc: $(DUKEC_TARGET) $(BUILD)/limine/BOOTX64.EFI
	java tools/Conformance.java --gc-stress $(GC_STRESS) --shards $(CONFORMANCE_SHARDS)

panic-tests: $(DUKEC_TARGET) $(BUILD)/limine/BOOTX64.EFI
	java tools/PanicTests.java

ktest: $(DUKEC_TARGET) $(BUILD)/limine/BOOTX64.EFI
	java tools/KernelTests.java

shell-test: all
	java tools/ShellTest.java

# jsc programs against node, on Linux, the Java back end and Duke. Needs node, and the x86 back end
# needs Docker unless this is x86-64 Linux; JS_BACKENDS=java,duke skips it.
js-test: $(DUKEC_TARGET) all
	java tools/JsTests.java

# Java programs built with dukec --user, against HotSpot, on Linux and Duke. The Linux run needs
# Docker unless this is x86-64 Linux; USER_BACKENDS=duke skips it.
user-test: $(DUKEC_TARGET) all
	java tools/UserJavaTests.java

# C programs built static against musl, Linux vs Duke. Needs musl-gcc on x86-64 Linux, or Docker.
c-test: all
	java tools/CTests.java

# Busybox built from its release tarball, Linux vs Duke. Needs Docker.
busybox-test: all
	java tools/BusyboxTest.java

disasm: $(BUILD)/kernel.elf
	objdump -d -M intel $(BUILD)/kernel.elf | less

clean:
	rm -rf $(BUILD)
	$(SCRIPT) ./gradlew -q clean
