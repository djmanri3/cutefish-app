"""Allocate an external DMA-BUF on a Linux test host, outside the compositor."""
import ctypes as c
import os
from contextlib import contextmanager

gbm = c.CDLL("libgbm.so.1")
ptr, u32 = c.c_void_p, c.c_uint32


def bind(name, result, *args):
    fn = getattr(gbm, "gbm_" + name)
    fn.argtypes = args
    fn.restype = result
    return fn


create_device = bind("create_device", ptr, c.c_int)
destroy_device = bind("device_destroy", None, ptr)
create_bo = bind("bo_create", ptr, ptr, u32, u32, u32, u32)
destroy_bo = bind("bo_destroy", None, ptr)
export_fd = bind("bo_get_fd", c.c_int, ptr)
stride = bind("bo_get_stride", u32, ptr)
modifier = bind("bo_get_modifier", c.c_uint64, ptr)
map_bo = bind("bo_map", ptr, ptr, u32, u32, u32, u32, u32, c.POINTER(u32), c.POINTER(ptr))
unmap_bo = bind("bo_unmap", None, ptr, ptr)


@contextmanager
def allocate(node, width, height):
    device_fd = os.open(node, os.O_RDWR | os.O_CLOEXEC)
    device = bo = None
    try:
        device = create_device(device_fd)
        assert device, "GBM device creation failed"
        # DRM_FORMAT_ABGR8888, GBM_BO_USE_RENDERING | GBM_BO_USE_LINEAR
        bo = create_bo(device, width, height, int.from_bytes(b"AB24", "little"), 4 | 16)
        assert bo, "GBM linear allocation failed"

        def read_pixels():
            pitch, data = u32(), ptr()
            addr = map_bo(bo, 0, 0, width, height, 1, c.byref(pitch), c.byref(data))
            assert addr, "GBM map failed"
            try:
                return b"".join(c.string_at(addr + y * pitch.value, width * 4) for y in range(height))
            finally:
                unmap_bo(bo, data)

        fd = export_fd(bo)
        assert fd >= 0
        try:
            yield fd, stride(bo), modifier(bo), read_pixels
        finally:
            os.close(fd)
    finally:
        if bo:
            destroy_bo(bo)
        if device:
            destroy_device(device)
        os.close(device_fd)
