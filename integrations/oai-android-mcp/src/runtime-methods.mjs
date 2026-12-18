/** 只撤销自己安装的包装，宿主或其他插件后续接管的方法不受影响。 */
export function replaceRuntimeMethod(target, key, value) {
  const own = Object.getOwnPropertyDescriptor(target, key);
  Object.defineProperty(target, key, { value, configurable: true, writable: true, enumerable: own?.enumerable ?? false });
  return () => {
    if (target[key] !== value) return;
    if (own) Object.defineProperty(target, key, own);
    else Reflect.deleteProperty(target, key);
  };
}
