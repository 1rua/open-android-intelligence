// 每取得一个验收资源就登记回收。逆序退出时保留主任务异常，清理失败也不得报告成功。
export class AcceptanceCleanup {
  #stack = new AsyncDisposableStack()

  defer(message, action) {
    this.#stack.defer(async () => {
      try {
        await action()
      } catch {
        // 插件、进程和文件系统的异常可能携带凭据、路径或对话正文。
        console.error(message)
        process.exitCode ||= 1
      }
    })
  }

  [Symbol.asyncDispose]() {
    return this.#stack.disposeAsync()
  }
}
