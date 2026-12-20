/*
 * Stub libhackrf, so engine.cpp can be built and tested on a desktop with no
 * radio and no USB stack. Every entry point succeeds and does nothing; the
 * tests drive the engine through its replay path, which needs no hardware.
 *
 * Without this, test_engine.cpp could only be linked against the real
 * libhackrf plus libusb, which is why the native tests were previously built
 * by hand. Keeping the stub in the repository makes that build reproducible.
 */
#include "hackrf.h"
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <linux/usbdevice_fs.h>

static const char *kName = "stub";

int hackrf_init(void) { return HACKRF_SUCCESS; }
int hackrf_exit(void) { return HACKRF_SUCCESS; }
const char *hackrf_library_version(void) { return kName; }
const char *hackrf_library_release(void) { return kName; }
const char *hackrf_error_name(enum hackrf_error e) { (void)e; return kName; }
const char *hackrf_board_id_name(enum hackrf_board_id id) { (void)id; return kName; }
const char *hackrf_board_rev_name(enum hackrf_board_rev r) { (void)r; return kName; }
const char *hackrf_usb_board_id_name(enum hackrf_usb_board_id id) { (void)id; return kName; }
const char *hackrf_filter_path_name(const enum rf_path_filter p) { (void)p; return kName; }

/*
 * Faithful on the one point the tests check: libusb_wrap_sys_device asks the
 * kernel for the fd's USB capabilities, so a file descriptor that is not a
 * usbfs node is rejected rather than half-opened. The stub does the same, so
 * "rejects a non-USB fd cleanly" is a real test and not a stub artefact.
 */
int hackrf_open_by_fd(int fd, hackrf_device **d) {
    unsigned int caps = 0;
    if (ioctl(fd, USBDEVFS_GET_CAPABILITIES, &caps) < 0) {
        *d = NULL;
        return HACKRF_ERROR_LIBUSB;
    }
    *d = (hackrf_device *)calloc(1, 1);
    return HACKRF_SUCCESS;
}
int hackrf_open(hackrf_device **d) { *d = (hackrf_device *)calloc(1, 1); return HACKRF_SUCCESS; }
int hackrf_close(hackrf_device *d) { free(d); return HACKRF_SUCCESS; }

int hackrf_board_id_read(hackrf_device *d, uint8_t *v) { (void)d; *v = 4; return HACKRF_SUCCESS; }
int hackrf_board_rev_read(hackrf_device *d, uint8_t *v) { (void)d; *v = 0; return HACKRF_SUCCESS; }
int hackrf_version_string_read(hackrf_device *d, char *v, uint8_t n) { (void)d; strncpy(v, kName, n); return HACKRF_SUCCESS; }
int hackrf_usb_api_version_read(hackrf_device *d, uint16_t *v) { (void)d; *v = 0x0108; return HACKRF_SUCCESS; }
int hackrf_board_partid_serialno_read(hackrf_device *d, read_partid_serialno_t *o) { (void)d; memset(o, 0, sizeof(*o)); return HACKRF_SUCCESS; }

int hackrf_set_sample_rate_manual(hackrf_device *d, uint32_t a, uint32_t b) { (void)d; (void)a; (void)b; return HACKRF_SUCCESS; }
int hackrf_set_sample_rate(hackrf_device *d, double f) { (void)d; (void)f; return HACKRF_SUCCESS; }
int hackrf_set_baseband_filter_bandwidth(hackrf_device *d, uint32_t b) { (void)d; (void)b; return HACKRF_SUCCESS; }
int hackrf_set_lna_gain(hackrf_device *d, uint32_t g) { (void)d; (void)g; return HACKRF_SUCCESS; }
int hackrf_set_vga_gain(hackrf_device *d, uint32_t g) { (void)d; (void)g; return HACKRF_SUCCESS; }
int hackrf_set_amp_enable(hackrf_device *d, uint8_t v) { (void)d; (void)v; return HACKRF_SUCCESS; }
int hackrf_set_antenna_enable(hackrf_device *d, uint8_t v) { (void)d; (void)v; return HACKRF_SUCCESS; }
int hackrf_set_freq(hackrf_device *d, uint64_t f) { (void)d; (void)f; return HACKRF_SUCCESS; }
int hackrf_init_sweep(hackrf_device *d, const uint16_t *r, int n, uint32_t b, uint32_t s, uint32_t o, enum sweep_style y) {
    (void)d; (void)r; (void)n; (void)b; (void)s; (void)o; (void)y; return HACKRF_SUCCESS;
}
int hackrf_start_rx_sweep(hackrf_device *d, hackrf_sample_block_cb_fn cb, void *ctx) { (void)d; (void)cb; (void)ctx; return HACKRF_SUCCESS; }
/* Fixed-tune receive, used by the video capture path. */
int hackrf_start_rx(hackrf_device *d, hackrf_sample_block_cb_fn cb, void *ctx) { (void)d; (void)cb; (void)ctx; return HACKRF_SUCCESS; }
int hackrf_stop_rx(hackrf_device *d) { (void)d; return HACKRF_SUCCESS; }
int hackrf_is_streaming(hackrf_device *d) { (void)d; return HACKRF_TRUE; }
