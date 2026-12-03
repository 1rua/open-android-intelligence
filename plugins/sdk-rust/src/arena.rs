use core::alloc::{GlobalAlloc, Layout};
use core::cell::UnsafeCell;

/// 只 bump、不回收的分配器。
///
/// 容量由插件在 [`crate::declare_plugin!`] 里通过 `arena_bytes` 选定。
/// 空间一次性归还（[`Bump::reset`]），不做单块回收：受保护插件的单次调用
/// 生命周期很短，回收逻辑本身是攻击面，宁可不要。
///
/// # Safety
///
/// `base` 用 [`UnsafeCell`] 暴露写权限，因此这里手工实现 `Sync`。
/// 前提：wasm 实例单线程，宿主串行调用；`alloc` 内部只在临界区内读写
/// `offset`，从不把 `base` 的裸指针长期外泄为 `&mut`。
pub struct Bump<const N: usize> {
    base: UnsafeCell<[u8; N]>,
    offset: UnsafeCell<usize>,
}

// 安全性：见结构体文档。实例只存在于单线程 wasm 模块或单线程测试中。
unsafe impl<const N: usize> Sync for Bump<N> {}

impl<const N: usize> Bump<N> {
    /// 构造一个空的缓冲区。
    #[must_use]
    pub const fn new() -> Self {
        Self {
            base: UnsafeCell::new([0u8; N]),
            offset: UnsafeCell::new(0),
        }
    }

    /// 已用字节数。
    #[must_use]
    pub fn used(&self) -> usize {
        // 安全性：单线程独占访问，offset 始终是已初始化值。
        unsafe { *self.offset.get() }
    }

    /// 剩余可分配字节数。
    #[must_use]
    pub fn remaining(&self) -> usize {
        N - self.used()
    }

    /// 一次性归还全部缓冲区。
    pub fn reset(&self) {
        // 安全性：单线程独占访问；调用方保证没有存活的引用指向这块内存。
        unsafe { *self.offset.get() = 0 };
    }

    /// 分配 `size` 字节，按 `align` 对齐。空间不足返回空指针。
    ///
    /// `align` 必须是 2 的幂且非 0。
    pub fn allocate(&self, size: usize, align: usize) -> *mut u8 {
        debug_assert!(align.is_power_of_two(), "align 必须是 2 的幂");
        let base = self.base.get().cast::<u8>();
        let offset = self.used();
        let padding = base.wrapping_add(offset).align_offset(align);
        let Some(start) = offset.checked_add(padding) else {
            return core::ptr::null_mut();
        };
        let Some(next) = start.checked_add(size).filter(|&next| next <= N) else {
            return core::ptr::null_mut();
        };
        // 安全性：单线程独占访问，且 start <= next <= N。
        unsafe {
            *self.offset.get() = next;
            base.add(start)
        }
    }
}

impl<const N: usize> Default for Bump<N> {
    fn default() -> Self {
        Self::new()
    }
}

// 安全性：返回的内存位于 `base` 数组内且按 layout 对齐；空间不足时返回空指针
// 由调用方（alloc 的 handle_alloc_error）处理。dealloc 故意为空：内存由
// 入口调用开始时的 reset 统一归还。
unsafe impl<const N: usize> GlobalAlloc for Bump<N> {
    unsafe fn alloc(&self, layout: Layout) -> *mut u8 {
        self.allocate(layout.size(), layout.align())
    }

    unsafe fn dealloc(&self, _ptr: *mut u8, _layout: Layout) {}
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn bump_allocates_aligned_and_contiguous() {
        let bump = Bump::<256>::new();
        let a = bump.allocate(3, 1);
        assert!(!a.is_null());
        let b = bump.allocate(4, 4);
        assert!(!b.is_null());
        assert_eq!(b as usize % 4, 0, "分配必须满足对齐要求");
        assert!(b as usize >= unsafe { a.add(3) } as usize, "分配不得重叠");
        assert_eq!(bump.used(), (b as usize - a as usize) + 4);
    }

    #[test]
    fn bump_returns_null_when_exhausted_and_recovers_after_reset() {
        let bump = Bump::<16>::new();
        assert!(!bump.allocate(16, 1).is_null());
        assert_eq!(bump.remaining(), 0);
        assert!(
            bump.allocate(1, 1).is_null(),
            "耗尽必须返回空指针而不是越界"
        );
        bump.reset();
        assert_eq!(bump.remaining(), 16);
        assert!(!bump.allocate(16, 1).is_null());
    }

    #[test]
    fn bump_alignment_never_overflows_the_arena() {
        let bump = Bump::<64>::new();
        // 先制造一个非对齐的偏移，再申请大对齐，尾部空间必须判定为不足。
        assert!(!bump.allocate(1, 1).is_null());
        assert!(bump.allocate(64, 64).is_null());
    }

    #[test]
    fn bump_rejects_a_size_that_would_overflow_without_consuming_space() {
        let bump = Bump::<16>::new();
        assert!(!bump.allocate(1, 1).is_null());
        assert!(bump.allocate(usize::MAX, 1).is_null());
        assert_eq!(bump.used(), 1);
    }
}
