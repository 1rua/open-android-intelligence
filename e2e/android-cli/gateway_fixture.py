"""仅替换已迁至独立仓库的网关边界，测试调度器的判断与报告。"""

import hashlib
import os
import re
import sqlite3
import sys
from contextlib import closing
from types import SimpleNamespace
from unittest.mock import patch

PACKAGE = "open_android_intelligence_gateway"


def account_paths(root, username):
    if not re.fullmatch(r"[a-z0-9_]+", username):
        raise ValueError("测试用户名格式无效")
    directory = root / username
    return SimpleNamespace(root=directory, database=directory / "credentials.db")


def digest(password):
    return hashlib.scrypt(password.encode(), salt=b"isolated-unit-test", n=1024, r=8, p=1)


def create_account(root, username, password):
    try:
        paths = account_paths(root, username)
    except ValueError:
        return 1, "", "用户名格式无效"
    paths.root.mkdir(mode=0o700, parents=True)
    with closing(sqlite3.connect(paths.database)) as database:
        database.execute("CREATE TABLE credentials (digest BLOB)")
        database.execute("INSERT INTO credentials VALUES (?)", (digest(password),))
        database.commit()
    return 0, "操作成功", ""


def verify(root, username, password):
    with closing(sqlite3.connect(account_paths(root, username).database)) as database:
        stored, = database.execute("SELECT digest FROM credentials").fetchone()
    return stored == digest(password)


def open_account(root, username):
    credentials = SimpleNamespace(verify_password=lambda password: verify(root, username, password))
    return SimpleNamespace(credentials=credentials, close=lambda: setattr(credentials, "closed", True))


def gateway_modules():
    return {
        PACKAGE: SimpleNamespace(),
        f"{PACKAGE}.account_paths": SimpleNamespace(account_paths=account_paths),
        f"{PACKAGE}.adapter": SimpleNamespace(AccountPasswordVerifier=lambda core: SimpleNamespace(
            verify=lambda account, user, password, context: account == user and verify(core.root, user, password),
        )),
        f"{PACKAGE}.core": SimpleNamespace(create_gateway_core=lambda root: SimpleNamespace(
            root=root, open_gateway_account=lambda user: open_account(root, user),
        )),
        f"{PACKAGE}.credentials": SimpleNamespace(
            hash_password=digest, verify_password=lambda password, hashed: hashed == digest(password),
        ),
    }


def install_gateway_fixture(case, orchestrator, root):
    case.enterContext(patch.dict(os.environ, {"HERMES_PLUGIN_ROOT": str(root / "external-plugin")}))
    case.enterContext(patch.dict(sys.modules, gateway_modules()))
    original = orchestrator.runner.run

    def run(command, **kwargs):
        if command == "python3 tools/check-openclaw-plugin-pin.py":
            return 0, "pin verified", ""
        if command == "tools/run-node24 npm run gateway:v2:conformance":
            return 0, "openclaw-typescript: 66/66 pass\nhermes-python: 66/66 pass", ""
        if "hermes-account.py" in str(command):
            if isinstance(command, list) and command[-3] == "create":
                return create_account(root, *command[-2:])
            return 0, "操作成功 {'readOnly': False}", ""
        return original(command, **kwargs)

    case.enterContext(patch.object(orchestrator.runner, "run", side_effect=run))
