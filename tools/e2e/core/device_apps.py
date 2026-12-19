"""在指定 Android 用户下安装、选择启动入口和启动应用。"""

from __future__ import annotations

from pathlib import Path

from .adb_command import E2EDeviceError, clear_before_launch

# Android 应用默认包名与主启动入口（见 AndroidManifest.xml）
DEFAULT_APP_PACKAGE = "com.openandroidintelligence.mobile"
DEFAULT_APP_ACTIVITY = ".MainActivityThemed"
DEFAULT_APK_REL_PATH = Path(
    "apps/android/app/build/outputs/apk/full/debug/app-full-debug.apk"
)


class DeviceApps:
    def get_current_user_id(self) -> int | None:
        """查询当前设备前台活动用户的整数 UID（支持多用户隔离场景）。"""
        self.ensure_device_connected()
        proc = self._run(
            ["shell", "am", "get-current-user"],
            check=False,
            timeout=self.command_timeout,
        )
        if proc.returncode != 0:
            return None
        for raw_line in (proc.stdout or "").splitlines():
            line = raw_line.strip()
            if line and line.isascii() and line.isdigit():
                return int(line)
        return None

    def _is_package_installed_for_user(
        self, package: str, user_id: int | None
    ) -> bool:
        """检查指定用户下是否已安装目标包。"""
        cmd = ["shell", "pm", "path"]
        if user_id is not None:
            cmd.extend(["--user", str(user_id)])
        cmd.append(package)
        proc = self._run(cmd, check=False, timeout=self.command_timeout)
        return proc.returncode == 0 and "package:" in (proc.stdout or "")

    def _install_existing_for_user(self, package: str, user_id: int) -> None:
        """为指定活动用户启用设备上已安装的应用包。"""
        cmd = ["shell", "pm", "install-existing", "--user", str(user_id), package]
        proc = self._run(
            cmd,
            check=False,
            timeout=max(self.command_timeout, 30.0),
        )
        combined = f"{proc.stdout or ''}\n{proc.stderr or ''}".strip()
        lowered = combined.lower()
        if (
            proc.returncode != 0
            or "failed" in lowered
            or "exception" in lowered
            or "doesn't exist" in lowered
            or "error:" in lowered
        ):
            raise E2EDeviceError(
                f"为用户 {user_id} 启用已安装应用失败 ({' '.join(cmd)}): {combined or f'code={proc.returncode}'}"
            )

    def is_package_installed(
        self, package: str = DEFAULT_APP_PACKAGE, user_id: int | None = None
    ) -> bool:
        """检查当前活动用户（或显式指定用户）下是否已安装指定包名。"""
        self.ensure_device_connected()
        target_user = self.get_current_user_id() if user_id is None else user_id
        return self._is_package_installed_for_user(package, target_user)

    def install_apk_if_needed(
        self,
        apk_path: Path | str | None = None,
        package: str = DEFAULT_APP_PACKAGE,
        force: bool = False,
        user_id: int | None = None,
    ) -> bool:
        """按需将调试 APK 安装到当前活动用户；返回 True 表示实际执行了安装。"""
        self.ensure_device_connected()
        target_user = self.get_current_user_id() if user_id is None else user_id
        target_apk = (
            Path(apk_path) if apk_path is not None else self.repo_root / DEFAULT_APK_REL_PATH
        )
        if not target_apk.is_absolute():
            target_apk = (self.repo_root / target_apk).resolve()

        already_installed = self._is_package_installed_for_user(package, target_user)
        if already_installed and not force:
            return False

        if not target_apk.is_file():
            # 若本地无 APK 构建产物但设备主用户已安装，尝试为当前多用户直接启用现有包
            if (
                not force
                and target_user is not None
                and self._is_package_installed_for_user(package, None)
            ):
                self._install_existing_for_user(package, target_user)
                if self._is_package_installed_for_user(package, target_user):
                    return True
            raise E2EDeviceError(f"未找到待安装 APK 文件: {target_apk}")

        install_timeout = max(self.command_timeout, 90.0)
        self._run(
            ["install", "-r", "-d", str(target_apk)], timeout=install_timeout
        )
        if target_user is not None and not self._is_package_installed_for_user(
            package, target_user
        ):
            self._install_existing_for_user(package, target_user)
        return True

    @staticmethod
    def _format_component(package: str, activity: str) -> str:
        """规范化拼接 `package/activity` 组件名。"""
        return activity if "/" in activity else f"{package}/{activity}"

    def _resolve_launcher_activity_for_user(
        self, package: str, user_id: int | None
    ) -> str | None:
        """按指定用户通过 PackageManager 解析当前启用的 LAUNCHER 主入口组件名。"""
        cmd = ["shell", "cmd", "package", "resolve-activity", "--brief"]
        if user_id is not None:
            cmd.extend(["--user", str(user_id)])
        cmd.extend(
            [
                "-a",
                "android.intent.action.MAIN",
                "-c",
                "android.intent.category.LAUNCHER",
                package,
            ]
        )
        proc = self._run(cmd, check=False, timeout=self.command_timeout)
        if proc.returncode != 0:
            return None
        for raw_line in reversed((proc.stdout or "").splitlines()):
            line = raw_line.strip()
            if not line or line.startswith("No activity"):
                continue
            if "/" in line and " " not in line and not line.startswith("priority="):
                return line
        return None

    def resolve_launcher_activity(
        self, package: str = DEFAULT_APP_PACKAGE, user_id: int | None = None
    ) -> str | None:
        """通过 PackageManager 解析当前活动用户实际启用的 LAUNCHER 主入口组件名。"""
        self.ensure_device_connected()
        target_user = self.get_current_user_id() if user_id is None else user_id
        return self._resolve_launcher_activity_for_user(package, target_user)

    def _launcher_components(self, package: str, activity: str | None, user_id: int | None) -> list[str]:
        """默认入口跟随当前图标，调用方指定其它组件时优先启动该组件。"""
        resolved = self._resolve_launcher_activity_for_user(package, user_id)
        requested = self._format_component(package, activity) if activity else None
        aliases = (resolved, requested) if activity == DEFAULT_APP_ACTIVITY else (requested, resolved)
        components = (*aliases, self._format_component(package, ".MainActivity"))
        return list(dict.fromkeys(component for component in components if component))

    def start_app(
        self,
        package: str = DEFAULT_APP_PACKAGE,
        activity: str | None = DEFAULT_APP_ACTIVITY,
        cold: bool = True,
        clear_data: bool = False,
        user_id: int | None = None,
    ) -> None:
        """启动目标 Android 应用（自动兼容多用户隔离与切换桌面图标别名导致的入口变更）。"""
        self.ensure_device_connected()
        target_user = self.get_current_user_id() if user_id is None else user_id
        user_args = ["--user", str(target_user)] if target_user is not None else []

        if clear_data:
            clear_before_launch(self._run, package, user_args, self.command_timeout)
        elif cold:
            self._run(
                ["shell", "am", "force-stop", *user_args, package],
                timeout=self.command_timeout,
            )

        candidates = self._launcher_components(package, activity, target_user)
        start_timeout = max(self.command_timeout, 25.0)
        errors: list[str] = []
        for component in candidates:
            flags: list[str] = []
            if cold:
                flags.append("-S")
            flags.extend([*user_args, "-W", "-n", component])
            proc = self._run(
                ["shell", "am", "start", *flags],
                check=False,
                timeout=start_timeout,
            )
            combined = f"{proc.stdout or ''}\n{proc.stderr or ''}".strip()
            has_am_error = (
                proc.returncode != 0
                or "does not exist" in combined
                or "Error type " in combined
                or "\nError:" in f"\n{combined}"
            )
            if not has_am_error:
                return
            errors.append(f"{component}: {combined or f'code={proc.returncode}'}")

        self._launch_with_monkey(package, start_timeout, errors)

    def _launch_with_monkey(self, package: str, start_timeout: float, errors: list[str]) -> None:
        monkey_proc = self._run(
            ["shell", "monkey", "-p", package, "-c", "android.intent.category.LAUNCHER", "1"],
            check=False,
            timeout=start_timeout,
        )
        if monkey_proc.returncode == 0:
            return
        monkey_err = (monkey_proc.stderr or monkey_proc.stdout or "").strip()
        errors.append(f"monkey: {monkey_err or f'code={monkey_proc.returncode}'}")
        raise E2EDeviceError(f"无法启动应用 {package}: {'; '.join(errors)}")
