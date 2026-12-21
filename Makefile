# Open Android Intelligence 工程统一命令入口
# 所有路径均相对于仓库根目录，禁止在此文件中写入任何绝对路径。

.PHONY: help bootstrap hooks quality-tools typecheck lock-check test-fast test-pr test-full

help:
	@printf '可用目标说明:\n'
	@printf '  make bootstrap   安装 Node、Python 测试及检查工具，并配置 Git Hooks 路径 (.githooks)\n'
	@printf '  make hooks       只启用仓库的提交检查，保留自定义钩子\n'
	@printf '  make quality-tools 安装固定版本的代码检查工具\n'
	@printf '  make typecheck   执行根目录 TypeScript 类型检查\n'
	@printf '  make lock-check  校验远端受控来源与版本锁一致性\n'
	@printf '  make test-fast   执行日常快速增量验证 (Level 1)\n'
	@printf '  make test-pr     执行 PR 准入验证 (Level 2)\n'
	@printf '  make test-full   执行全量回归验证 (Level 3)\n'

bootstrap:
	bash tools/quality/install.sh --with-tests
	npm ci
	npm ci --prefix tools/remote-server
	npm ci --prefix tools/remote-interop
	@$(MAKE) hooks

hooks:
	@set -eu; \
	test -f .githooks/pre-commit && test -x .githooks/pre-commit || { echo '请先恢复 .githooks/pre-commit 及其执行权限' >&2; exit 1; }; \
	if path=$$(git config --get core.hooksPath); then \
		test "$$path" = .githooks || { echo '已配置其他钩子目录，请在现有提交钩子中调用 .githooks/pre-commit' >&2; exit 1; }; \
	else \
		test "$$?" = 1 || exit 1; \
		dir=$$(git rev-parse --git-path hooks); \
		for hook in "$$dir"/*; do \
			case "$$hook" in *.sample) continue ;; esac; \
			if test -f "$$hook" && test -x "$$hook"; then echo '默认目录已有钩子，请在现有提交钩子中调用 .githooks/pre-commit' >&2; exit 1; fi; \
		done; \
		git config --local core.hooksPath .githooks; \
	fi; \
	echo '已为本仓库启用 .githooks'

quality-tools:
	bash tools/quality/install.sh

typecheck:
	npm run typecheck

lock-check:
	npm run lock:check

test-fast:
	npm run test:fast

test-pr:
	npm run test:pr

test-full:
	npm run test:full
