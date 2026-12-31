#define _GNU_SOURCE
/*
 * Aurora Touch Mapper helper.
 *
 * Runs as root through PServerBinder, grabs the Odin controller and creates a
 * virtual multitouch screen. Controller buttons are mapped to normalized touch
 * positions from a simple config file.
 */
#include <ctype.h>
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <linux/input.h>
#include <linux/uinput.h>
#include <math.h>
#include <poll.h>
#include <signal.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

#define TOUCHMAP_VERSION 2
#define MAX_TOUCH 10

/*
 * Explicit ABS_MT_SLOT ownership. Every owner gets a slot that no other owner
 * can ever allocate, including combo sticks while the right stick is in
 * MOUSE/OFF mode and combo tap touches scheduled by the main loop.
 */
#define SLOT_MAP_BASE 0
#define SLOT_MAP_COUNT 5
#define SLOT_COMBO 5
#define SLOT_STICK 6
#define SLOT_RIGHT 7
#define SLOT_TAP_BASE 8
#define SLOT_TAP_COUNT 2
#define MAX_TAPS SLOT_TAP_COUNT

#define RIGHT_OFF 0
#define RIGHT_SWIPE 1
#define RIGHT_MOUSE 2
#define RIGHT_MOBA 3
#define RIGHT_JOYSTICK 4
#define RIGHT_AIM 5
#define MAX_COMBOS 48
#define MAX_SHORTCUTS 16
#define SHORTCUT_SOCKET_NAME "pavo-touchmap-shortcuts"
#define COMBO_TAP_MS 70LL
#define CENTER_TAP_MS 55LL

struct map_entry {
    int code;
    float x;
    float y;
    int slot;
    int down;
};

static struct map_entry maps[KEY_MAX + 1];
static int map_count;
static int ui_fd = -1;
static int src_fd = -1;
static volatile sig_atomic_t stop_requested;
static int next_tracking = 1;
static int hat_x;
static int hat_y;
static int hat_key_x;
static int hat_key_y;
static char pid_path[512];
static int client_pid;
static uid_t peer_uid = (uid_t)-1;

static int stick_enabled;
static int stick_axis_x = ABS_X;
static int stick_axis_y = ABS_Y;
static float stick_cx = 0.18f;
static float stick_cy = 0.62f;
static float stick_radius = 0.16f;
static int stick_raw_x;
static int stick_raw_y;
static int stick_slot = SLOT_STICK;
static int stick_down;

static int right_mode;
static int right_axis_x = ABS_Z;
static int right_axis_y = ABS_RZ;
static float right_cx = 0.78f;
static float right_cy = 0.64f;
static float right_radius = 0.16f;
static int right_raw_x;
static int right_raw_y;
static int right_slot = -1;
static int right_down;
static int right_hold_enabled;
static int right_hold_code = BTN_THUMBR;
static int right_held = 1;

#define COMBO_LEFT_JOY 3001
#define COMBO_RIGHT_JOY 3002
#define COMBO_CODE_MAX 3002
#define COMBO_STICK_RADIUS 0.16f

struct combo_entry {
    int modifier;
    int button;
    float x;
    float y;
    float radius;
    int active;
    int down;
    int slot;
    int gesture_armed;
    int gesture_moved;
    int gesture_tapped;
};

static struct combo_entry combos[MAX_COMBOS];
static int combo_count;
static int combo_mod_down[COMBO_CODE_MAX + 1];
static int shortcut_codes[MAX_SHORTCUTS];
static int shortcut_count;
static int shortcut_fd = -1;
static char shortcut_buf[2048];
static size_t shortcut_buf_len;
static unsigned char shortcut_held[KEY_MAX + 1];
static long long shortcut_unavail_log_ms;
static long long shortcut_error_log_ms;
static int key_debug;
static int combo_left_joy_down;
static int combo_right_joy_down;
static int combo_stick_index = -1;

struct tap_entry {
    int active;
    int slot;
    int tracking;
    long long release_at;
};

static struct tap_entry taps[MAX_TAPS];

static int r3_stick_enabled;
static float r3_cx = 0.80f;
static float r3_cy = 0.60f;
static float r3_radius = 0.16f;
static int r3_held;
static int r3_used;
static float aim_x;
static float aim_input;
static float aim_speed;
static long long aim_last_ms;

static int mouse_fd = -1;
static float mouse_accum_x;
static float mouse_accum_y;
static int mouse_left_down;
static int mouse_right_down;
static long long last_mouse_ms;
static long long monotonic_ms(void);
static int aim_debug;

/* Logical editor coordinates are rotated into the panel's natural portrait
 * raw touch space. Default matches the existing landscape mapping. */
static int screen_w;
static int screen_h;
static int screen_rotation = 90;

static void on_signal(int sig) {
    (void)sig;
    stop_requested = 1;
}

static long long monotonic_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (long long)ts.tv_sec * 1000LL + ts.tv_nsec / 1000000LL;
}

static void sleep_ms(long long ms) {
    if (ms <= 0) return;
    struct timespec req;
    req.tv_sec = (time_t)(ms / 1000LL);
    req.tv_nsec = (long)((ms % 1000LL) * 1000000LL);
    struct timespec rem;
    while (nanosleep(&req, &rem) < 0 && errno == EINTR) {
        if (stop_requested) return;
        req = rem;
    }
}

static long long now_ms(void) {
    return monotonic_ms();
}

/* Write a complete event, retrying short writes, EINTR and transient EAGAIN. */
static int write_event_fd(int fd, const struct input_event *ev) {
    if (fd < 0) return -1;
    const char *p = (const char *)ev;
    size_t left = sizeof(*ev);
    int retries = 0;
    while (left > 0) {
        ssize_t n = write(fd, p, left);
        if (n > 0) {
            p += n;
            left -= (size_t)n;
            continue;
        }
        if (n < 0 && errno == EINTR) continue;
        if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) {
            if (++retries > 40) return -1;
            struct pollfd pfd;
            pfd.fd = fd;
            pfd.events = POLLOUT;
            pfd.revents = 0;
            int pr;
            do {
                pr = poll(&pfd, 1, 2);
            } while (pr < 0 && errno == EINTR);
            if (pr <= 0 && retries > 8) return -1;
            if (pr > 0 && (pfd.revents & (POLLERR | POLLHUP | POLLNVAL))) return -1;
            continue;
        }
        return -1;
    }
    return 0;
}

static void emit(int type, int code, int value) {
    struct input_event ev;
    memset(&ev, 0, sizeof(ev));
    ev.type = (uint16_t)type;
    ev.code = (uint16_t)code;
    ev.value = value;
    if (ui_fd >= 0) {
        if (write_event_fd(ui_fd, &ev) < 0) {
            static long long last_log;
            long long now = now_ms();
            if (now - last_log > 5000) {
                last_log = now;
                fprintf(stderr, "uinput write failed: %s\n", strerror(errno));
            }
        }
    }
}

static void sync_report(void) {
    emit(EV_SYN, SYN_REPORT, 0);
}

static int map_for(int code) {
    if (code < 0 || code > KEY_MAX) return -1;
    if (!maps[code].code) return -1;
    return code;
}

static int right_touch_enabled(void) {
    return right_mode == RIGHT_SWIPE || right_mode == RIGHT_MOBA
            || right_mode == RIGHT_JOYSTICK || right_mode == RIGHT_AIM;
}

static int right_gate_open(void) {
    return !right_hold_enabled || right_held;
}

static int r3_zone_active(void) {
    return r3_stick_enabled && r3_held;
}

static int combo_stick_active(void) {
    return combo_stick_index >= 0 && combo_stick_index < combo_count
            && combos[combo_stick_index].active;
}

static float active_right_cx(void) {
    if (r3_zone_active()) return r3_cx;
    if (combo_stick_active()) return combos[combo_stick_index].x;
    return right_cx;
}

static float active_right_cy(void) {
    if (r3_zone_active()) return r3_cy;
    if (combo_stick_active()) return combos[combo_stick_index].y;
    return right_cy;
}

static float active_right_radius(void) {
    if (r3_zone_active()) return r3_radius;
    if (combo_stick_active()) return combos[combo_stick_index].radius;
    return right_radius;
}

static void touch_down(int code);
static void touch_up(int code);
static int free_slot(void);
static int active_touches(void);
static void touch_coords(float sx, float sy, int *raw_x, int *raw_y);
static void right_release(void);
static void right_start_at(float sx, float sy);
static void right_emit_position(void);
static void combo_stick_activate(int index);
static void combo_stick_deactivate(int index);
static void combo_stick_claim(int index);
static void combo_stick_release_handover(int index);
static void combo_tap(int index);
static void aim_tick(void);
static void handle_key_event(int code, int value, int forward_shortcut);
static int schedule_tap(float sx, float sy, long long duration_ms);

static int shortcut_is_reserved(int code) {
    for (int i = 0; i < shortcut_count; i++) {
        if (shortcut_codes[i] == code) return 1;
    }
    return 0;
}

static void shortcut_log_unavailable(const char *reason) {
    long long now = now_ms();
    if (now - shortcut_unavail_log_ms >= 5000) {
        shortcut_unavail_log_ms = now;
        fprintf(stderr, "shortcut socket unavailable: %s\n", reason);
    }
}

static void shortcut_log_error(const char *what) {
    long long now = now_ms();
    if (now - shortcut_error_log_ms >= 5000) {
        shortcut_error_log_ms = now;
        fprintf(stderr, "shortcut %s failed: %s\n", what, strerror(errno));
    }
}

static void shortcut_close(int drop_pending) {
    if (shortcut_fd >= 0) {
        close(shortcut_fd);
        shortcut_fd = -1;
    }
    if (drop_pending) shortcut_buf_len = 0;
}

static int shortcut_connect(void) {
    if (shortcut_fd >= 0) return 1;
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return 0;
    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    addr.sun_path[0] = 0;
    size_t len = strlen(SHORTCUT_SOCKET_NAME);
    if (len > sizeof(addr.sun_path) - 2) len = sizeof(addr.sun_path) - 2;
    memcpy(addr.sun_path + 1, SHORTCUT_SOCKET_NAME, len);
    socklen_t slen = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + len);
    if (connect(fd, (struct sockaddr *)&addr, slen) < 0) {
        close(fd);
        return 0;
    }
    struct ucred cred;
    socklen_t cred_len = sizeof(cred);
    if (getsockopt(fd, SOL_SOCKET, SO_PEERCRED, &cred, &cred_len) < 0
            || cred.uid != peer_uid) {
        close(fd);
        return 0;
    }
    int flags = fcntl(fd, F_GETFL, 0);
    if (flags >= 0) fcntl(fd, F_SETFL, flags | O_NONBLOCK);
    shortcut_fd = fd;
    return 1;
}

static void shortcut_flush(void) {
    if (shortcut_fd < 0 || shortcut_buf_len == 0) return;
    while (shortcut_buf_len > 0) {
        ssize_t sent = send(shortcut_fd, shortcut_buf, shortcut_buf_len,
                MSG_NOSIGNAL | MSG_DONTWAIT);
        if (sent > 0) {
            shortcut_buf_len -= (size_t)sent;
            if (shortcut_buf_len > 0) {
                memmove(shortcut_buf, shortcut_buf + sent, shortcut_buf_len);
            }
            continue;
        }
        if (sent < 0 && errno == EINTR) continue;
        if (sent < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) break;
        shortcut_log_error("send");
        shortcut_close(1);
        break;
    }
}

static void shortcut_queue_line(const char *line, size_t n) {
    if (shortcut_fd < 0 || n == 0 || n > sizeof(shortcut_buf)) return;
    if (shortcut_buf_len + n > sizeof(shortcut_buf)) {
        shortcut_flush();
        while (shortcut_buf_len + n > sizeof(shortcut_buf) && shortcut_buf_len > 0) {
            char *nl = memchr(shortcut_buf, '\n', shortcut_buf_len);
            size_t drop = nl ? (size_t)(nl - shortcut_buf + 1) : shortcut_buf_len;
            memmove(shortcut_buf, shortcut_buf + drop, shortcut_buf_len - drop);
            shortcut_buf_len -= drop;
        }
    }
    if (shortcut_buf_len + n > sizeof(shortcut_buf)) return;
    memcpy(shortcut_buf + shortcut_buf_len, line, n);
    shortcut_buf_len += n;
    shortcut_flush();
}

static void shortcut_send(int code, int value) {
    if (code < 0 || code > KEY_MAX) return;
    if (key_debug) fprintf(stderr, "shortcut %d %d\n", code, value);
    if (!shortcut_connect()) {
        if (value == 0) shortcut_held[code] = 0;
        shortcut_log_unavailable("connect");
        return;
    }
    char line[64];
    int n = snprintf(line, sizeof(line), "K %d %d\n", code, value);
    if (n <= 0 || (size_t)n >= sizeof(line)) return;
    shortcut_queue_line(line, (size_t)n);
    if (value == 1) shortcut_held[code] = 1;
    else if (value == 0) shortcut_held[code] = 0;
}

static void shortcut_release_held(void) {
    if (shortcut_fd < 0) {
        if (!shortcut_connect()) {
            memset(shortcut_held, 0, sizeof(shortcut_held));
            return;
        }
    }
    for (int code = 0; code <= KEY_MAX; code++) {
        if (!shortcut_held[code]) continue;
        shortcut_held[code] = 0;
        char line[64];
        int n = snprintf(line, sizeof(line), "K %d 0\n", code);
        if (n > 0 && (size_t)n < sizeof(line)) {
            shortcut_queue_line(line, (size_t)n);
        }
    }
    long long deadline = now_ms() + 200;
    while (shortcut_fd >= 0 && shortcut_buf_len > 0 && now_ms() < deadline) {
        shortcut_flush();
        if (shortcut_fd < 0 || shortcut_buf_len == 0) break;
        struct pollfd pfd;
        pfd.fd = shortcut_fd;
        pfd.events = POLLOUT;
        pfd.revents = 0;
        int pr = poll(&pfd, 1, 10);
        if (pr < 0 && errno != EINTR) break;
        if (pr > 0 && (pfd.revents & (POLLERR | POLLHUP | POLLNVAL))) break;
    }
}

static void shortcut_release_all(void) {
    shortcut_release_held();
    shortcut_flush();
    shortcut_close(1);
}

static int combo_code_valid(int code) {
    if (code == COMBO_LEFT_JOY || code == COMBO_RIGHT_JOY) return 1;
    if (code <= 0 || code > KEY_MAX) return 0;
    /* Avoid using the synthetic/high key range reserved for UI/internals. */
    return code <= KEY_MAX;
}

static int combo_pair_valid(int modifier, int button) {
    if (!combo_code_valid(modifier) || !combo_code_valid(button)) return 0;
    if (modifier == button) return 0;
    if ((modifier == COMBO_LEFT_JOY || modifier == COMBO_RIGHT_JOY)
            && (button == COMBO_LEFT_JOY || button == COMBO_RIGHT_JOY)) {
        return 0;
    }
    return 1;
}

static int combo_is_modifier(int code) {
    for (int i = 0; i < combo_count; i++) {
        if (combos[i].modifier == code) return 1;
    }
    return 0;
}

static int combo_is_first_gate(int code) {
    for (int i = 0; i < combo_count; i++) {
        if (combos[i].modifier == code) return 1;
    }
    return 0;
}

static void combo_release_modifier(int code) {
    int deact = -1;
    for (int i = 0; i < combo_count; i++) {
        if (combos[i].modifier != code) continue;
        if (combos[i].gesture_armed && !combos[i].gesture_tapped) {
            if (right_down) {
                right_release();
            } else {
                combo_tap(i);
            }
        }
        if (combo_stick_index == i) combo_stick_release_handover(i);
        combos[i].gesture_armed = 0;
        combos[i].gesture_moved = 0;
        combos[i].gesture_tapped = 0;
        if (!combos[i].active) continue;
        combos[i].active = 0;
        if (combo_stick_index == i) deact = i;
    }
    if (deact >= 0) combo_stick_deactivate(deact);
}

static int combo_activate(int button) {
    if (!combo_code_valid(button)) return 0;
    for (int i = 0; i < combo_count; i++) {
        if (combos[i].active || combos[i].button != button) continue;
        if (!combo_mod_down[combos[i].modifier]) continue;
        combos[i].active = 1;
        combo_stick_activate(i);
        return 1;
    }
    return 0;
}

static void combo_arm_first_gate(int modifier) {
    for (int i = 0; i < combo_count; i++) {
        if (combos[i].modifier != modifier) continue;
        if (!combo_mod_down[modifier]) continue;
        combos[i].gesture_armed = 1;
        combos[i].gesture_moved = combo_right_joy_down;
        combos[i].gesture_tapped = 0;
        combos[i].active = 1;
        combo_stick_claim(i);
        return;
    }
}

static void combo_tap(int index) {
    if (index < 0 || index >= combo_count) return;
    if (!schedule_tap(combos[index].x, combos[index].y, COMBO_TAP_MS)) {
        if (key_debug) fprintf(stderr, "combo tap: no free tap slot\n");
    }
}

static int combo_active_for_button(int button) {
    for (int i = 0; i < combo_count; i++) {
        if (combos[i].active && combos[i].button == button) return i;
    }
    return -1;
}

static void combo_joystick_state(int code, int down) {
    if (code == COMBO_RIGHT_JOY) {
        if (down) {
            // The right stick was deflected while the first button was held.
            for (int i = 0; i < combo_count; i++) {
                if (combos[i].gesture_armed) combos[i].gesture_moved = 1;
            }
            if (combo_is_modifier(code)) {
                combo_mod_down[code] = 1;
                combo_arm_first_gate(code);
            }
        } else {
            if (right_down) right_release();
            for (int i = 0; i < combo_count; i++) {
                if (!combos[i].gesture_armed) continue;
                if (combo_stick_index == i) combos[i].gesture_tapped = 1;
                combos[i].gesture_moved = 0;
            }
            if (combo_is_modifier(code)) {
                combo_mod_down[code] = 0;
                combo_release_modifier(code);
            }
        }
        return;
    }
    if (down) {
        if (combo_active_for_button(code) >= 0) return;
        if (combo_is_modifier(code)) {
            combo_mod_down[code] = 1;
            combo_arm_first_gate(code);
        }
        combo_activate(code);
    } else {
        if (combo_is_modifier(code)) {
            combo_mod_down[code] = 0;
            combo_release_modifier(code);
        }
        int ci = combo_active_for_button(code);
        if (ci >= 0) {
            combos[ci].active = 0;
            combo_stick_deactivate(ci);
        }
    }
}

static void combo_update_joysticks(void) {
    /* Joystick combos must work even when the left stick or right-stick mode
     * is disabled in the normal mapping. */
    float lx = (float)stick_raw_x / 32767.0f;
    float ly = (float)stick_raw_y / 32767.0f;
    int left = hypotf(lx, ly) >= 0.12f;
    if (left != combo_left_joy_down) {
        combo_left_joy_down = left;
        combo_joystick_state(COMBO_LEFT_JOY, left);
    }
    float rx = (float)right_raw_x / 32767.0f;
    float ry = (float)right_raw_y / 32767.0f;
    int right = hypotf(rx, ry) >= 0.06f;
    if (right != combo_right_joy_down) {
        combo_right_joy_down = right;
        combo_joystick_state(COMBO_RIGHT_JOY, right);
    }
}

static int slot_in_use(int slot) {
    if (slot < 0 || slot >= MAX_TOUCH) return 1;
    for (int c = 0; c <= KEY_MAX; c++) {
        if (maps[c].down && maps[c].slot == slot) return 1;
    }
    if (stick_down && stick_slot == slot) return 1;
    if (right_down && right_slot == slot) return 1;
    for (int i = 0; i < MAX_TAPS; i++) {
        if (taps[i].active && taps[i].slot == slot) return 1;
    }
    return 0;
}

static int free_slot(void) {
    for (int i = 0; i < SLOT_MAP_COUNT; i++) {
        int slot = SLOT_MAP_BASE + i;
        if (!slot_in_use(slot)) return slot;
    }
    return -1;
}

static int free_tap_index(void) {
    for (int i = 0; i < MAX_TAPS; i++) {
        if (!taps[i].active) {
            int slot = SLOT_TAP_BASE + i;
            if (!slot_in_use(slot)) return i;
        }
    }
    return -1;
}

static int active_touches(void) {
    int n = 0;
    for (int c = 0; c <= KEY_MAX; c++) if (maps[c].down) n++;
    if (stick_down) n++;
    if (right_down) n++;
    for (int i = 0; i < MAX_TAPS; i++) if (taps[i].active) n++;
    return n;
}

static void touch_begin(void) {
    if (active_touches() == 0) emit(EV_KEY, BTN_TOUCH, 1);
}

static void touch_end_check(void) {
    if (active_touches() == 0) {
        emit(EV_KEY, BTN_TOUCH, 0);
        sync_report();
    }
}

static int next_tracking_id(void) {
    int tracking = next_tracking++;
    if (next_tracking > 65534) next_tracking = 1;
    return tracking;
}

static void touch_coords(float sx, float sy, int *raw_x, int *raw_y) {
    if (sx < 0.f) sx = 0.f;
    if (sx > 1.f) sx = 1.f;
    if (sy < 0.f) sy = 0.f;
    if (sy > 1.f) sy = 1.f;
    float rx;
    float ry;
    switch (screen_rotation) {
        case 0:
            rx = sx;
            ry = sy;
            break;
        case 180:
            rx = 1.f - sx;
            ry = 1.f - sy;
            break;
        case 270:
            rx = sy;
            ry = 1.f - sx;
            break;
        case 90:
        default:
            /* Existing landscape panel mapping: portrait 1080x1920 -> logical
             * 1920x1080, they are rotated 90 degrees apart. */
            rx = 1.f - sy;
            ry = sx;
            break;
    }
    float x = rx * 32767.0f;
    float y = ry * 32767.0f;
    if (x < 0.f) x = 0.f;
    if (x > 32767.f) x = 32767.f;
    if (y < 0.f) y = 0.f;
    if (y > 32767.f) y = 32767.f;
    *raw_x = (int)x;
    *raw_y = (int)y;
}

static void touch_down(int code) {
    if (code < 0 || code > KEY_MAX) return;
    struct map_entry *m = &maps[code];
    if (m->down) return;
    int slot = free_slot();
    if (slot < 0) return;
    int x, y;
    touch_coords(m->x, m->y, &x, &y);
    int tracking = next_tracking_id();
    touch_begin();
    emit(EV_ABS, ABS_MT_SLOT, slot);
    emit(EV_ABS, ABS_MT_TRACKING_ID, tracking);
    emit(EV_ABS, ABS_MT_POSITION_X, x);
    emit(EV_ABS, ABS_MT_POSITION_Y, y);
    emit(EV_ABS, ABS_MT_PRESSURE, 140);
    emit(EV_ABS, ABS_MT_TOUCH_MAJOR, 18);
    sync_report();
    m->slot = slot;
    m->down = 1;
}

static void touch_up(int code) {
    if (code < 0 || code > KEY_MAX) return;
    struct map_entry *m = &maps[code];
    if (!m->down) return;
    emit(EV_ABS, ABS_MT_SLOT, m->slot);
    emit(EV_ABS, ABS_MT_TRACKING_ID, -1);
    sync_report();
    m->down = 0;
    m->slot = -1;
    touch_end_check();
}

static int schedule_tap(float sx, float sy, long long duration_ms) {
    int idx = free_tap_index();
    if (idx < 0) return 0;
    int slot = SLOT_TAP_BASE + idx;
    int x, y;
    touch_coords(sx, sy, &x, &y);
    int tracking = next_tracking_id();
    touch_begin();
    emit(EV_ABS, ABS_MT_SLOT, slot);
    emit(EV_ABS, ABS_MT_TRACKING_ID, tracking);
    emit(EV_ABS, ABS_MT_POSITION_X, x);
    emit(EV_ABS, ABS_MT_POSITION_Y, y);
    emit(EV_ABS, ABS_MT_PRESSURE, 140);
    emit(EV_ABS, ABS_MT_TOUCH_MAJOR, 18);
    sync_report();
    if (duration_ms < 10) duration_ms = 10;
    taps[idx].active = 1;
    taps[idx].slot = slot;
    taps[idx].tracking = tracking;
    taps[idx].release_at = now_ms() + duration_ms;
    return 1;
}

static long long service_taps(long long now) {
    long long next = -1;
    for (int i = 0; i < MAX_TAPS; i++) {
        if (!taps[i].active) continue;
        if (now >= taps[i].release_at) {
            emit(EV_ABS, ABS_MT_SLOT, taps[i].slot);
            emit(EV_ABS, ABS_MT_TRACKING_ID, -1);
            sync_report();
            taps[i].active = 0;
            touch_end_check();
        } else {
            long long rem = taps[i].release_at - now;
            if (next < 0 || rem < next) next = rem;
        }
    }
    return next;
}

static void cancel_taps(void) {
    int had = 0;
    for (int i = 0; i < MAX_TAPS; i++) {
        if (!taps[i].active) continue;
        emit(EV_ABS, ABS_MT_SLOT, taps[i].slot);
        emit(EV_ABS, ABS_MT_TRACKING_ID, -1);
        sync_report();
        taps[i].active = 0;
        had = 1;
    }
    if (had) touch_end_check();
}

static void stick_release(void) {
    if (!stick_down) return;
    emit(EV_ABS, ABS_MT_SLOT, stick_slot);
    emit(EV_ABS, ABS_MT_TRACKING_ID, -1);
    sync_report();
    stick_down = 0;
    touch_end_check();
}

static void stick_start(void);

static void stick_emit_position(void) {
    if (!stick_enabled) return;
    float nx = (float)stick_raw_x / 32767.0f;
    float ny = (float)stick_raw_y / 32767.0f;
    float mag = sqrtf(nx * nx + ny * ny);
    float dead = 0.11f;
    if (mag < dead) {
        if (stick_down) stick_release();
        return;
    }
    if (!stick_down) stick_start();
    if (!stick_down) return;
    if (mag > 1.f) mag = 1.f;
    nx = nx / mag * ((mag - dead) / (1.f - dead));
    ny = ny / mag * ((mag - dead) / (1.f - dead));
    if (nx > 1.f) nx = 1.f;
    if (nx < -1.f) nx = -1.f;
    if (ny > 1.f) ny = 1.f;
    if (ny < -1.f) ny = -1.f;
    float rx = stick_radius * 9.0f / 16.0f;
    float ry = stick_radius;
    float sx = stick_cx + nx * rx;
    float sy = stick_cy + ny * ry;
    int x, y;
    touch_coords(sx, sy, &x, &y);
    emit(EV_ABS, ABS_MT_SLOT, stick_slot);
    emit(EV_ABS, ABS_MT_POSITION_X, x);
    emit(EV_ABS, ABS_MT_POSITION_Y, y);
    emit(EV_ABS, ABS_MT_PRESSURE, 128);
    emit(EV_ABS, ABS_MT_TOUCH_MAJOR, 18);
    sync_report();
}

static void stick_start(void) {
    if (!stick_enabled || stick_down) return;
    if (slot_in_use(SLOT_STICK)) return;
    stick_slot = SLOT_STICK;
    int tracking = next_tracking_id();
    touch_begin();
    emit(EV_ABS, ABS_MT_SLOT, stick_slot);
    emit(EV_ABS, ABS_MT_TRACKING_ID, tracking);
    int x, y;
    touch_coords(stick_cx, stick_cy, &x, &y);
    emit(EV_ABS, ABS_MT_POSITION_X, x);
    emit(EV_ABS, ABS_MT_POSITION_Y, y);
    emit(EV_ABS, ABS_MT_PRESSURE, 128);
    emit(EV_ABS, ABS_MT_TOUCH_MAJOR, 18);
    sync_report();
    stick_down = 1;
}

static void right_release(void) {
    if (!right_down) return;
    emit(EV_ABS, ABS_MT_SLOT, right_slot);
    emit(EV_ABS, ABS_MT_TRACKING_ID, -1);
    sync_report();
    right_down = 0;
    right_slot = -1;
    touch_end_check();
}

static void right_start_at(float sx, float sy) {
    int combo_owned = combo_stick_active() && !r3_zone_active();
    if ((!right_touch_enabled() && !combo_owned) || right_down) return;
    int slot = combo_owned ? SLOT_COMBO : SLOT_RIGHT;
    if (slot_in_use(slot)) return;
    right_slot = slot;
    int tracking = next_tracking_id();
    touch_begin();
    emit(EV_ABS, ABS_MT_SLOT, right_slot);
    emit(EV_ABS, ABS_MT_TRACKING_ID, tracking);
    int x, y;
    touch_coords(sx, sy, &x, &y);
    emit(EV_ABS, ABS_MT_POSITION_X, x);
    emit(EV_ABS, ABS_MT_POSITION_Y, y);
    emit(EV_ABS, ABS_MT_PRESSURE, 128);
    emit(EV_ABS, ABS_MT_TOUCH_MAJOR, 18);
    sync_report();
    right_down = 1;
}

static void right_start(void) {
    right_start_at(active_right_cx(), active_right_cy());
}

static void right_emit_position(void) {
    if (!right_touch_enabled() && !combo_stick_active()) return;
    if (!right_gate_open() && !combo_stick_active()) return;
    float nx = (float)right_raw_x / 32767.0f;
    float ny = (float)right_raw_y / 32767.0f;
    float mag = sqrtf(nx * nx + ny * ny);
    float dead = r3_zone_active() ? 0.035f : 0.11f;
    if (mag < dead) {
        if (right_down) right_release();
        return;
    }
    if (!right_down) right_start();
    if (!right_down) return;
    if (mag > 1.f) mag = 1.f;
    nx = nx / mag * ((mag - dead) / (1.f - dead));
    ny = ny / mag * ((mag - dead) / (1.f - dead));
    if (nx > 1.f) nx = 1.f;
    if (nx < -1.f) nx = -1.f;
    if (ny > 1.f) ny = 1.f;
    if (ny < -1.f) ny = -1.f;
    float radius = active_right_radius();
    float rx = radius * 9.0f / 16.0f;
    float ry = radius;
    float sx = active_right_cx() + nx * rx;
    float sy = active_right_cy() + ny * ry;
    int x, y;
    touch_coords(sx, sy, &x, &y);
    emit(EV_ABS, ABS_MT_SLOT, right_slot);
    emit(EV_ABS, ABS_MT_POSITION_X, x);
    emit(EV_ABS, ABS_MT_POSITION_Y, y);
    emit(EV_ABS, ABS_MT_PRESSURE, 128);
    emit(EV_ABS, ABS_MT_TOUCH_MAJOR, 18);
    sync_report();
}

static void combo_stick_activate(int index) {
    if (index < 0 || index >= combo_count) return;
    combo_stick_index = index;
    if (r3_zone_active()) return;
    if (right_down) right_release();
    aim_input = 0.f;
    aim_speed = 0.f;
    mouse_accum_x = 0.f;
    mouse_accum_y = 0.f;
    right_start_at(combos[index].x, combos[index].y);
    float mag = hypotf((float)right_raw_x / 32767.0f,
            (float)right_raw_y / 32767.0f);
    if (mag >= 0.11f) right_emit_position();
}

static void combo_stick_deactivate(int index) {
    if (combo_stick_index != index) return;
    if (right_down) right_release();
    if (!r3_zone_active()) {
        // Port R3's release tap: let go of the held direction, then tap centre
        // via the scheduled tap path so there is a real, non-zero touch.
        schedule_tap(combos[index].x, combos[index].y, CENTER_TAP_MS);
    }
    combo_stick_index = -1;
    for (int i = 0; i < combo_count; i++) {
        if (i != index && combos[i].active) {
            combo_stick_activate(i);
            return;
        }
    }
    if (r3_zone_active()) return;
    if (right_mode == RIGHT_AIM) {
        aim_last_ms = 0;
        aim_tick();
    } else if (right_mode != RIGHT_MOUSE) {
        right_emit_position();
    }
}

static void combo_stick_claim(int index) {
    if (index < 0 || index >= combo_count) return;
    combo_stick_index = index;
    if (r3_zone_active()) return;
    if (right_down) right_release();
    aim_input = 0.f;
    aim_speed = 0.f;
    mouse_accum_x = 0.f;
    mouse_accum_y = 0.f;
    float mag = hypotf((float)right_raw_x / 32767.0f,
            (float)right_raw_y / 32767.0f);
    if (mag >= 0.06f) {
        right_emit_position();
        combos[index].gesture_moved = 1;
    }
}

static void combo_stick_release_handover(int index) {
    if (combo_stick_index != index) return;
    if (right_down) right_release();
    combos[index].active = 0;
    combo_stick_index = -1;
    if (r3_zone_active()) return;
    if (right_mode == RIGHT_AIM) {
        aim_last_ms = 0;
        aim_tick();
    } else if (right_mode != RIGHT_MOUSE) {
        right_emit_position();
    }
}

static int aim_needs_tick(void) {
    if (right_mode != RIGHT_AIM) return 0;
    if (combo_stick_active() && !r3_zone_active()) return 0;
    if (!right_gate_open()) return 0;
    if (right_down) return 1;
    if (fabsf((float)right_raw_x / 32767.0f) > 0.10f) return 1;
    if (fabsf(aim_input) >= 0.012f || fabsf(aim_speed) >= 0.000008f) return 1;
    return 0;
}

static void aim_tick(void) {
    if (right_mode != RIGHT_AIM) return;
    if (combo_stick_active() && !r3_zone_active()) return;
    if (!right_gate_open()) {
        aim_input = 0.f;
        aim_speed = 0.f;
        if (right_down) right_release();
        return;
    }
    if (r3_zone_active() && fabsf((float)right_raw_x / 32767.0f) > 0.11f) {
        r3_used = 1;
    }
    float rx = (float)right_raw_x / 32767.0f;
    const float dead = 0.10f;
    float target = 0.f;
    if (fabsf(rx) > dead) {
        target = (rx < 0.f ? -1.f : 1.f) * ((fabsf(rx) - dead) / (1.f - dead));
    }
    if (!right_down && target == 0.f && fabsf(aim_input) < 0.012f
            && fabsf(aim_speed) < 0.000008f) {
        aim_input = 0.f;
        aim_speed = 0.f;
        return;
    }
    long long now = now_ms();
    long long elapsed = now - aim_last_ms;
    if (elapsed < 4LL) return;
    if (elapsed > 20LL) elapsed = 20LL;
    aim_last_ms = now;
    float dt = (float)elapsed;

    // Low-pass the stick input, then integrate a smoothed angular swipe speed.
    // This removes the stair-step feel of raw 120 Hz axis reports while keeping
    // a full sweep responsive at full deflection.
    float inputBlend = 1.f - expf(-dt / 10.f);
    aim_input += (target - aim_input) * inputBlend;
    float desired = aim_input * 0.00028f;
    float speedBlend = 1.f - expf(-dt / 6.f);
    aim_speed += (desired - aim_speed) * speedBlend;

    if (!right_down && fabsf(aim_input) < 0.012f
            && fabsf(aim_speed) < 0.000008f) {
        aim_speed = 0.f;
        aim_input = 0.f;
        return;
    }
    if (!right_down) {
        aim_x = active_right_cx();
        right_start_at(aim_x, active_right_cy());
        if (!right_down) return;
    }

    float cx = active_right_cx();
    float cy = active_right_cy();
    float range = active_right_radius() * 9.0f / 16.0f;
    if (range < 0.01f) range = 0.01f;
    aim_x += aim_speed * dt;
    float minX = cx - range;
    float maxX = cx + range;
    if (aim_x > maxX) {
        // Finish this horizontal swipe at the edge, lift and restart at the
        // opposite edge. There is no visible joystick base and the hero keeps
        // the facing angle while the new swipe begins.
        right_release();
        aim_x = minX;
        right_start_at(aim_x, cy);
    } else if (aim_x < minX) {
        right_release();
        aim_x = maxX;
        right_start_at(aim_x, cy);
    }
    if (!right_down) return;
    int x, y;
    touch_coords(aim_x, cy, &x, &y);
    emit(EV_ABS, ABS_MT_SLOT, right_slot);
    emit(EV_ABS, ABS_MT_POSITION_X, x);
    emit(EV_ABS, ABS_MT_POSITION_Y, y);
    emit(EV_ABS, ABS_MT_PRESSURE, 128);
    emit(EV_ABS, ABS_MT_TOUCH_MAJOR, 18);
    sync_report();
    if (aim_debug) {
        fprintf(stderr, "AIM t=%lld dt=%.1f raw=%d input=%.4f speed=%.6f x=%.5f\n",
                now, dt, right_raw_x, aim_input, aim_speed, aim_x);
    }

    if (fabsf(aim_input) < 0.008f && fabsf(aim_speed) < 0.000004f) {
        // The swipe has fully coasted to rest. The next right-stick movement
        // starts a fresh swipe; the game keeps the last hero facing.
        right_release();
        aim_input = 0.f;
        aim_speed = 0.f;
    }
}

static void mouse_emit(int type, int code, int value) {
    if (mouse_fd < 0) return;
    struct input_event ev;
    memset(&ev, 0, sizeof(ev));
    ev.type = (uint16_t)type;
    ev.code = (uint16_t)code;
    ev.value = value;
    if (write_event_fd(mouse_fd, &ev) < 0) {
        static long long last_log;
        long long now = now_ms();
        if (now - last_log > 5000) {
            last_log = now;
            fprintf(stderr, "virtual mouse write failed: %s\n", strerror(errno));
        }
    }
}

static void mouse_sync(void) {
    mouse_emit(EV_SYN, SYN_REPORT, 0);
}

static int mouse_needs_tick(void) {
    if (mouse_fd < 0 || right_mode != RIGHT_MOUSE) return 0;
    if (combo_stick_active() && !r3_zone_active()) return 0;
    if (!right_gate_open()) return 0;
    if (right_raw_x == 0 && right_raw_y == 0
            && fabsf(mouse_accum_x) < 1.f && fabsf(mouse_accum_y) < 1.f) {
        return 0;
    }
    return 1;
}

static void mouse_tick(void) {
    if (mouse_fd < 0 || right_mode != RIGHT_MOUSE) return;
    if (combo_stick_active() && !r3_zone_active()) return;
    if (!right_gate_open()) return;
    if (right_raw_x == 0 && right_raw_y == 0) return;
    long long now = now_ms();
    if (now - last_mouse_ms < 15LL) return;
    last_mouse_ms = now;
    mouse_accum_x += (float)right_raw_x * 0.00110f;
    mouse_accum_y += (float)right_raw_y * 0.00110f;
    int sx = (int)mouse_accum_x;
    int sy = (int)mouse_accum_y;
    mouse_accum_x -= sx;
    mouse_accum_y -= sy;
    if (sx == 0 && sy == 0) return;
    if (sx != 0) mouse_emit(EV_REL, REL_X, sx);
    if (sy != 0) mouse_emit(EV_REL, REL_Y, sy);
    mouse_sync();
}

static void mouse_button(int button, int down) {
    if (mouse_fd < 0) return;
    if (button == BTN_LEFT) mouse_left_down = down;
    if (button == BTN_RIGHT) mouse_right_down = down;
    mouse_emit(EV_KEY, button, down ? 1 : 0);
    mouse_sync();
}

static void reset_input_state(void) {
    for (int i = 0; i < combo_count; i++) {
        combos[i].active = 0;
        combos[i].gesture_armed = 0;
        combos[i].gesture_moved = 0;
        combos[i].gesture_tapped = 0;
    }
    for (int i = 0; i <= COMBO_CODE_MAX; i++) combo_mod_down[i] = 0;
    combo_stick_index = -1;
    combo_left_joy_down = 0;
    combo_right_joy_down = 0;
    stick_raw_x = 0;
    stick_raw_y = 0;
    right_raw_x = 0;
    right_raw_y = 0;
    hat_x = 0;
    hat_y = 0;
    hat_key_x = 0;
    hat_key_y = 0;
    r3_held = 0;
    r3_used = 0;
    right_held = right_hold_enabled ? 0 : 1;
    aim_input = 0.f;
    aim_speed = 0.f;
    aim_last_ms = 0;
    aim_x = 0.f;
    mouse_accum_x = 0.f;
    mouse_accum_y = 0.f;
    last_mouse_ms = 0;
    for (int i = 0; i < MAX_TAPS; i++) taps[i].active = 0;
}

static void release_all(void) {
    int had_touch = active_touches() > 0;
    cancel_taps();
    for (int c = 0; c <= KEY_MAX; c++) {
        if (maps[c].down) touch_up(c);
    }
    stick_release();
    right_release();
    if (mouse_left_down) mouse_button(BTN_LEFT, 0);
    if (mouse_right_down) mouse_button(BTN_RIGHT, 0);
    for (int i = 0; i < combo_count; i++) {
        combos[i].active = 0;
        combos[i].gesture_armed = 0;
        combos[i].gesture_moved = 0;
        combos[i].gesture_tapped = 0;
    }
    combo_stick_index = -1;
    hat_key_x = 0;
    hat_key_y = 0;
    if (had_touch && active_touches() == 0) {
        emit(EV_KEY, BTN_TOUCH, 0);
        sync_report();
    }
}

static void handle_key_event(int code, int value, int forward_shortcut) {
    if (value != 0 && value != 1) return;
    /* Update combo modifier state in strict input order before dispatching
     * this same event, replacing the old modifier pre-pass. */
    if (!shortcut_is_reserved(code) && combo_is_modifier(code)) {
        if (value == 1) {
            combo_mod_down[code] = 1;
            combo_arm_first_gate(code);
        } else {
            combo_mod_down[code] = 0;
            combo_release_modifier(code);
        }
    }
    if (forward_shortcut) shortcut_send(code, value);
    if (shortcut_is_reserved(code)) return;
    if (key_debug && value == 1) fprintf(stderr, "key %d\n", code);
    if (r3_stick_enabled && code == BTN_THUMBR) {
        if (value == 1) {
            if (combo_activate(code)) return;
            r3_held = 1;
            r3_used = 0;
            if (right_down) right_release();
            aim_input = 0.f;
            aim_speed = 0.f;
            float mag = hypotf((float)right_raw_x / 32767.0f,
                    (float)right_raw_y / 32767.0f);
            if (right_mode == RIGHT_AIM) {
                if (mag >= 0.035f) {
                    r3_used = 1;
                    aim_last_ms = 0;
                    aim_tick();
                }
            } else if (right_touch_enabled() && mag >= 0.035f) {
                r3_used = 1;
                right_emit_position();
            }
        } else {
            int r3ci = combo_active_for_button(code);
            if (r3ci >= 0) {
                combos[r3ci].active = 0;
                combo_stick_deactivate(r3ci);
                return;
            }
            if (right_down) right_release();
            if (right_touch_enabled() && right_mode != RIGHT_MOUSE) {
                // Trigger R3 on release, never on press. Use the scheduled
                // tap path so the tap has a non-zero duration.
                schedule_tap(active_right_cx(), active_right_cy(), CENTER_TAP_MS);
            }
            r3_held = 0;
            r3_used = 0;
            aim_input = 0.f;
            aim_speed = 0.f;
            if (right_mode == RIGHT_AIM) {
                aim_last_ms = 0;
                aim_tick();
            } else if (right_touch_enabled()) {
                right_emit_position();
            }
        }
        return;
    }
    if (right_hold_enabled && code == right_hold_code) {
        if (value == 1) {
            right_held = 1;
            if (map_for(code) >= 0) touch_down(code);
            if (right_mode == RIGHT_MOUSE) {
                mouse_tick();
            } else if (right_mode == RIGHT_AIM) {
                aim_last_ms = 0;
                aim_tick();
            } else if (right_touch_enabled()) {
                right_emit_position();
            }
        } else {
            right_held = 0;
            if (map_for(code) >= 0) touch_up(code);
            if (right_down) right_release();
            aim_input = 0.f;
            aim_speed = 0.f;
            mouse_accum_x = 0.f;
            mouse_accum_y = 0.f;
        }
        return;
    }
    int ci = combo_active_for_button(code);
    if (value == 1) {
        if (combo_activate(code)) return;
    } else if (ci >= 0) {
        combos[ci].active = 0;
        combo_stick_deactivate(ci);
        return;
    }
    if (right_mode == RIGHT_MOUSE && right_gate_open()
            && (code == BTN_TR || code == BTN_TR2)) {
        int button = code == BTN_TR ? BTN_LEFT : BTN_RIGHT;
        mouse_button(button, value == 1);
        return;
    }
    if (combo_is_first_gate(code)) return;
    if (map_for(code) < 0) return;
    if (value == 1) touch_down(code);
    else touch_up(code);
}

static void update_hat_axis(int *current_key, int dir, int neg_code, int pos_code) {
    int want = dir < 0 ? neg_code : (dir > 0 ? pos_code : 0);
    if (*current_key == want) return;
    if (*current_key) handle_key_event(*current_key, 0, 1);
    *current_key = want;
    if (want) handle_key_event(want, 1, 1);
}

static void update_hat(void) {
    update_hat_axis(&hat_key_x, hat_x, 546, 547);
    update_hat_axis(&hat_key_y, hat_y, 544, 545);
}

static int abs_setup(int fd, int code, int min, int max) {
    struct uinput_abs_setup setup;
    memset(&setup, 0, sizeof(setup));
    setup.code = (uint16_t)code;
    setup.absinfo.minimum = min;
    setup.absinfo.maximum = max;
    setup.absinfo.fuzz = 0;
    setup.absinfo.flat = 0;
    return ioctl(fd, UI_ABS_SETUP, &setup);
}

static void destroy_uinput(int *fd, int created) {
    if (*fd < 0) return;
    if (created) ioctl(*fd, UI_DEV_DESTROY);
    close(*fd);
    *fd = -1;
}

static int create_touchscreen(void) {
    int created = 0;
    ui_fd = open("/dev/uinput", O_WRONLY | O_NONBLOCK | O_CLOEXEC);
    if (ui_fd < 0) return 0;
    int fail = 0;
    if (ioctl(ui_fd, UI_SET_EVBIT, EV_SYN) < 0) fail = 1;
    if (!fail && ioctl(ui_fd, UI_SET_EVBIT, EV_KEY) < 0) fail = 1;
    if (!fail && ioctl(ui_fd, UI_SET_EVBIT, EV_ABS) < 0) fail = 1;
    if (!fail && ioctl(ui_fd, UI_SET_KEYBIT, BTN_TOUCH) < 0) fail = 1;
    if (!fail && ioctl(ui_fd, UI_SET_PROPBIT, INPUT_PROP_DIRECT) < 0) fail = 1;
    const char *phys = "pavo-touchmap/input0";
    if (!fail && ioctl(ui_fd, UI_SET_PHYS, phys) < 0) fail = 1;
    if (!fail && abs_setup(ui_fd, ABS_MT_SLOT, 0, MAX_TOUCH - 1) < 0) fail = 1;
    if (!fail && abs_setup(ui_fd, ABS_MT_TRACKING_ID, 0, 65535) < 0) fail = 1;
    if (!fail && abs_setup(ui_fd, ABS_MT_POSITION_X, 0, 32767) < 0) fail = 1;
    if (!fail && abs_setup(ui_fd, ABS_MT_POSITION_Y, 0, 32767) < 0) fail = 1;
    if (!fail && abs_setup(ui_fd, ABS_MT_PRESSURE, 0, 255) < 0) fail = 1;
    if (!fail && abs_setup(ui_fd, ABS_MT_TOUCH_MAJOR, 0, 255) < 0) fail = 1;
    if (!fail && abs_setup(ui_fd, ABS_X, 0, 32767) < 0) fail = 1;
    if (!fail && abs_setup(ui_fd, ABS_Y, 0, 32767) < 0) fail = 1;

    struct uinput_setup setup;
    memset(&setup, 0, sizeof(setup));
    setup.id.bustype = BUS_VIRTUAL;
    setup.id.vendor = 0x2020;
    setup.id.product = 0x0222;
    setup.id.version = 0x0001;
    snprintf(setup.name, sizeof(setup.name), "Aurora Virtual Touch");
    if (!fail && ioctl(ui_fd, UI_DEV_SETUP, &setup) < 0) fail = 1;
    if (!fail && ioctl(ui_fd, UI_DEV_CREATE) < 0) fail = 1;
    if (fail) {
        int saved = errno;
        destroy_uinput(&ui_fd, created);
        errno = saved;
        return 0;
    }
    created = 1;
    return 1;
}

static int verify_virtual_touchscreen(long long timeout_ms) {
    long long deadline = now_ms() + timeout_ms;
    do {
        DIR *dir = opendir("/sys/class/input");
        if (dir) {
            struct dirent *de;
            while ((de = readdir(dir)) != NULL) {
                if (strncmp(de->d_name, "event", 5) != 0) continue;
                char path[320];
                snprintf(path, sizeof(path), "/sys/class/input/%s/device/name",
                        de->d_name);
                FILE *f = fopen(path, "r");
                if (!f) continue;
                char name[128];
                if (fgets(name, sizeof(name), f)) {
                    if (strstr(name, "Aurora Virtual Touch")) {
                        fclose(f);
                        closedir(dir);
                        return 1;
                    }
                }
                fclose(f);
            }
            closedir(dir);
        }
        if (now_ms() >= deadline) break;
        sleep_ms(20);
    } while (!stop_requested);
    return 0;
}

static int create_mouse(void) {
    int created = 0;
    mouse_fd = open("/dev/uinput", O_WRONLY | O_NONBLOCK | O_CLOEXEC);
    if (mouse_fd < 0) return 0;
    int fail = 0;
    if (ioctl(mouse_fd, UI_SET_EVBIT, EV_SYN) < 0) fail = 1;
    if (!fail && ioctl(mouse_fd, UI_SET_EVBIT, EV_KEY) < 0) fail = 1;
    if (!fail && ioctl(mouse_fd, UI_SET_EVBIT, EV_REL) < 0) fail = 1;
    if (!fail && ioctl(mouse_fd, UI_SET_KEYBIT, BTN_LEFT) < 0) fail = 1;
    if (!fail && ioctl(mouse_fd, UI_SET_KEYBIT, BTN_RIGHT) < 0) fail = 1;
    if (!fail && ioctl(mouse_fd, UI_SET_RELBIT, REL_X) < 0) fail = 1;
    if (!fail && ioctl(mouse_fd, UI_SET_RELBIT, REL_Y) < 0) fail = 1;
    if (!fail && ioctl(mouse_fd, UI_SET_PROPBIT, INPUT_PROP_POINTER) < 0) fail = 1;
    const char *phys = "pavo-touchmap/mouse0";
    if (!fail && ioctl(mouse_fd, UI_SET_PHYS, phys) < 0) fail = 1;

    struct uinput_setup setup;
    memset(&setup, 0, sizeof(setup));
    setup.id.bustype = BUS_VIRTUAL;
    setup.id.vendor = 0x2020;
    setup.id.product = 0x0223;
    setup.id.version = 0x0001;
    snprintf(setup.name, sizeof(setup.name), "Aurora Virtual Mouse");
    if (!fail && ioctl(mouse_fd, UI_DEV_SETUP, &setup) < 0) fail = 1;
    if (!fail && ioctl(mouse_fd, UI_DEV_CREATE) < 0) fail = 1;
    if (fail) {
        int saved = errno;
        destroy_uinput(&mouse_fd, created);
        errno = saved;
        return 0;
    }
    created = 1;
    return 1;
}

static int test_bit(const unsigned long *bits, int bit) {
    return (int)((bits[bit / (8 * sizeof(unsigned long))]
            >> (bit % (8 * sizeof(unsigned long)))) & 1UL);
}

static int verify_controller_capabilities(const char *path) {
    int fd = open(path, O_RDONLY | O_NONBLOCK | O_CLOEXEC);
    if (fd < 0) return 0;
    unsigned long evbits[8];
    unsigned long keybits[(KEY_MAX / (8 * sizeof(unsigned long))) + 2];
    unsigned long absbits[(ABS_MAX / (8 * sizeof(unsigned long))) + 2];
    memset(evbits, 0, sizeof(evbits));
    memset(keybits, 0, sizeof(keybits));
    memset(absbits, 0, sizeof(absbits));
    int ok = 0;
    if (ioctl(fd, EVIOCGBIT(0, sizeof(evbits)), evbits) >= 0
            && ioctl(fd, EVIOCGBIT(EV_KEY, sizeof(keybits)), keybits) >= 0
            && ioctl(fd, EVIOCGBIT(EV_ABS, sizeof(absbits)), absbits) >= 0) {
        int has_key = test_bit(evbits, EV_KEY);
        int has_abs = test_bit(evbits, EV_ABS);
        int has_gamepad = test_bit(keybits, 304) || test_bit(keybits, 305)
                || test_bit(keybits, 310) || test_bit(keybits, 318);
        int has_sticks = test_bit(absbits, ABS_X) && test_bit(absbits, ABS_Y);
        ok = has_key && has_abs && has_gamepad && has_sticks;
    }
    close(fd);
    return ok;
}

static int controller_name_excluded(const char *name) {
    if (!name || !name[0]) return 1;
    if (strcasestr(name, "pavo")) return 1;
    if (strcasestr(name, "virtual")) return 1;
    if (strcasestr(name, "aurora")) return 1;
    if (strcasestr(name, "uinput")) return 1;
    return 0;
}

static void controller_name_extract(const char *src, char *out, size_t size) {
    out[0] = 0;
    const char *q1 = strchr(src, '"');
    if (!q1) return;
    const char *q2 = strchr(q1 + 1, '"');
    if (!q2) return;
    size_t len = (size_t)(q2 - q1 - 1);
    if (len >= size) len = size - 1;
    memcpy(out, q1 + 1, len);
    out[len] = 0;
}

static void controller_event_extract(const char *handlers, char *out, size_t size) {
    out[0] = 0;
    char copy[512];
    snprintf(copy, sizeof(copy), "%s", handlers);
    char *save = NULL;
    for (char *tok = strtok_r(copy, " \t\r\n", &save); tok;
         tok = strtok_r(NULL, " \t\r\n", &save)) {
        if (strncmp(tok, "event", 5) == 0 && isdigit((unsigned char)tok[5])) {
            snprintf(out, size, "/dev/input/%s", tok);
            return;
        }
    }
}

static int find_controller(char *out, size_t size) {
    FILE *f = fopen("/proc/bus/input/devices", "re");
    if (!f) return 0;
    char line[512];
    char name[256] = {0};
    char handlers[512] = {0};
    int best_rank = 0;
    char best_path[128] = {0};
    while (fgets(line, sizeof(line), f) != NULL) {
        if (line[0] == '\n' || line[0] == '\r') {
            if (handlers[0]) {
                char path[128];
                controller_event_extract(handlers, path, sizeof(path));
                if (path[0] && !controller_name_excluded(name)
                        && verify_controller_capabilities(path)) {
                    int rank = 1;
                    if (strcasestr(name, "odin")
                            && (strcasestr(name, "controller") || strcasestr(name, "gamepad"))) {
                        rank = 3;
                    } else if (strcasestr(name, "controller")
                            || strcasestr(name, "gamepad")
                            || strcasestr(name, "joystick")
                            || strcasestr(name, "xbox")) {
                        rank = 2;
                    }
                    if (rank > best_rank) {
                        best_rank = rank;
                        snprintf(best_path, sizeof(best_path), "%s", path);
                    }
                }
            }
            name[0] = 0;
            handlers[0] = 0;
            continue;
        }
        if (strncmp(line, "N: Name=", 8) == 0) {
            controller_name_extract(line + 8, name, sizeof(name));
        } else if (strncmp(line, "H: Handlers=", 12) == 0) {
            snprintf(handlers, sizeof(handlers), "%s", line + 12);
        }
    }
    if (handlers[0]) {
        char path[128];
        controller_event_extract(handlers, path, sizeof(path));
        if (path[0] && !controller_name_excluded(name)
                && verify_controller_capabilities(path)) {
            int rank = 1;
            if (strcasestr(name, "odin")
                    && (strcasestr(name, "controller") || strcasestr(name, "gamepad"))) {
                rank = 3;
            } else if (strcasestr(name, "controller")
                    || strcasestr(name, "gamepad")
                    || strcasestr(name, "joystick")
                    || strcasestr(name, "xbox")) {
                rank = 2;
            }
            if (rank > best_rank) {
                best_rank = rank;
                snprintf(best_path, sizeof(best_path), "%s", path);
            }
        }
    }
    fclose(f);
    if (best_rank > 0 && best_path[0]) {
        snprintf(out, size, "%s", best_path);
        return 1;
    }
    return 0;
}

static int trailing_ok(const char *line, int offset) {
    if (offset < 0) return 0;
    const char *p = line + offset;
    while (*p == ' ' || *p == '\t' || *p == '\r' || *p == '\n') p++;
    return *p == '\0';
}

static int key_code_valid(int code) {
    return code > 0 && code <= KEY_MAX;
}

static int axis_code_valid(int code) {
    return code >= 0 && code <= ABS_MAX;
}

static float clampf(float v, float lo, float hi) {
    if (!isfinite(v)) return lo;
    if (v < lo) return lo;
    if (v > hi) return hi;
    return v;
}

static void reset_config_globals(void) {
    memset(maps, 0, sizeof(maps));
    for (int i = 0; i <= KEY_MAX; i++) maps[i].slot = -1;
    map_count = 0;
    memset(combos, 0, sizeof(combos));
    for (int i = 0; i < MAX_COMBOS; i++) combos[i].slot = -1;
    combo_count = 0;
    memset(combo_mod_down, 0, sizeof(combo_mod_down));
    memset(shortcut_codes, 0, sizeof(shortcut_codes));
    shortcut_count = 0;
    stick_enabled = 0;
    stick_axis_x = ABS_X;
    stick_axis_y = ABS_Y;
    stick_cx = 0.18f;
    stick_cy = 0.62f;
    stick_radius = 0.16f;
    stick_raw_x = 0;
    stick_raw_y = 0;
    stick_slot = SLOT_STICK;
    stick_down = 0;
    right_mode = RIGHT_OFF;
    right_axis_x = ABS_Z;
    right_axis_y = ABS_RZ;
    right_cx = 0.78f;
    right_cy = 0.64f;
    right_radius = 0.16f;
    right_raw_x = 0;
    right_raw_y = 0;
    right_slot = -1;
    right_down = 0;
    right_hold_enabled = 0;
    right_hold_code = BTN_THUMBR;
    right_held = 1;
    r3_stick_enabled = 0;
    r3_cx = 0.80f;
    r3_cy = 0.60f;
    r3_radius = 0.16f;
    r3_held = 0;
    r3_used = 0;
    combo_left_joy_down = 0;
    combo_right_joy_down = 0;
    combo_stick_index = -1;
    hat_x = 0;
    hat_y = 0;
    hat_key_x = 0;
    hat_key_y = 0;
    for (int i = 0; i < MAX_TAPS; i++) taps[i].active = 0;
    screen_w = 0;
    screen_h = 0;
    screen_rotation = 90;
}

static int load_config(const char *path) {
    int fd = open(path, O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
    if (fd < 0) return 0;
    FILE *f = fdopen(fd, "r");
    if (!f) {
        close(fd);
        return 0;
    }
    reset_config_globals();
    char line[256];
    int count = 0;
    while (fgets(line, sizeof(line), f)) {
        char *p = line;
        while (*p == ' ' || *p == '\t') p++;
        if (*p == '\0' || *p == '\n' || *p == '\r' || *p == '#') continue;
        int n = -1;
        int sc;
        if (sscanf(p, "shortcut %d%n", &sc, &n) == 1 && trailing_ok(p, n)) {
            if (key_code_valid(sc) && shortcut_count < MAX_SHORTCUTS) {
                int dup = 0;
                for (int i = 0; i < shortcut_count; i++) {
                    if (shortcut_codes[i] == sc) dup = 1;
                }
                if (!dup) shortcut_codes[shortcut_count++] = sc;
            }
            continue;
        }
        int code;
        float x, y;
        n = -1;
        if (sscanf(p, "map %d %f %f%n", &code, &x, &y, &n) == 3
                && trailing_ok(p, n)) {
            if (!key_code_valid(code) || !isfinite(x) || !isfinite(y)) continue;
            x = clampf(x, 0.f, 1.f);
            y = clampf(y, 0.f, 1.f);
            if (!maps[code].code) count++;
            maps[code].code = code;
            maps[code].x = x;
            maps[code].y = y;
            maps[code].slot = -1;
            maps[code].down = 0;
            continue;
        }
        int cm, cb;
        float ccx, ccy, crad = 0.f;
        n = -1;
        int comboFields = sscanf(p, "combo %d %d %f %f %f%n",
                &cm, &cb, &ccx, &ccy, &crad, &n);
        if (comboFields == 5 && trailing_ok(p, n)) {
            if (combo_pair_valid(cm, cb)
                    && isfinite(ccx) && isfinite(ccy) && isfinite(crad)
                    && combo_count < MAX_COMBOS) {
                struct combo_entry *e = &combos[combo_count++];
                memset(e, 0, sizeof(*e));
                e->modifier = cm;
                e->button = cb;
                e->x = clampf(ccx, 0.f, 1.f);
                e->y = clampf(ccy, 0.f, 1.f);
                e->radius = clampf(crad, 0.06f, 0.30f);
                e->slot = -1;
            }
            continue;
        }
        n = -1;
        comboFields = sscanf(p, "combo %d %d %f %f%n", &cm, &cb, &ccx, &ccy, &n);
        if (comboFields == 4 && trailing_ok(p, n)) {
            if (combo_pair_valid(cm, cb)
                    && isfinite(ccx) && isfinite(ccy)
                    && combo_count < MAX_COMBOS) {
                struct combo_entry *e = &combos[combo_count++];
                memset(e, 0, sizeof(*e));
                e->modifier = cm;
                e->button = cb;
                e->x = clampf(ccx, 0.f, 1.f);
                e->y = clampf(ccy, 0.f, 1.f);
                e->radius = COMBO_STICK_RADIUS;
                e->slot = -1;
            }
            continue;
        }
        int ax, ay;
        float cx, cy, radius;
        n = -1;
        if (sscanf(p, "stick %d %d %f %f %f%n",
                &ax, &ay, &cx, &cy, &radius, &n) == 5 && trailing_ok(p, n)) {
            if (axis_code_valid(ax) && axis_code_valid(ay) && ax != ay
                    && isfinite(cx) && isfinite(cy) && isfinite(radius)) {
                stick_enabled = 1;
                stick_axis_x = ax;
                stick_axis_y = ay;
                stick_cx = clampf(cx, 0.f, 1.f);
                stick_cy = clampf(cy, 0.f, 1.f);
                stick_radius = clampf(radius, 0.06f, 0.24f);
            }
            continue;
        }
        int mode;
        n = -1;
        if (sscanf(p, "rstick %d %d %d %f %f %f%n",
                &mode, &ax, &ay, &cx, &cy, &radius, &n) == 6
                && trailing_ok(p, n)) {
            if (axis_code_valid(ax) && axis_code_valid(ay) && ax != ay
                    && isfinite(cx) && isfinite(cy) && isfinite(radius)) {
                right_mode = (mode < 0 || mode > RIGHT_AIM) ? RIGHT_OFF : mode;
                right_axis_x = ax;
                right_axis_y = ay;
                right_cx = clampf(cx, 0.f, 1.f);
                right_cy = clampf(cy, 0.f, 1.f);
                right_radius = clampf(radius, 0.06f, 0.24f);
            }
            continue;
        }
        int hcode;
        float hx, hy;
        n = -1;
        if (sscanf(p, "rholdmap %d %f %f%n", &hcode, &hx, &hy, &n) == 3
                && trailing_ok(p, n)) {
            if (key_code_valid(hcode) && isfinite(hx) && isfinite(hy)) {
                if (!maps[hcode].code) count++;
                maps[hcode].code = hcode;
                maps[hcode].x = clampf(hx, 0.f, 1.f);
                maps[hcode].y = clampf(hy, 0.f, 1.f);
                maps[hcode].slot = -1;
                maps[hcode].down = 0;
                right_hold_enabled = 1;
                right_hold_code = hcode;
                right_held = 0;
            }
            continue;
        }
        float r3x, r3y, r3r;
        n = -1;
        if (sscanf(p, "r3stick %f %f %f%n", &r3x, &r3y, &r3r, &n) == 3
                && trailing_ok(p, n)) {
            if (isfinite(r3x) && isfinite(r3y) && isfinite(r3r)) {
                r3_stick_enabled = 1;
                r3_cx = clampf(r3x, 0.f, 1.f);
                r3_cy = clampf(r3y, 0.f, 1.f);
                r3_radius = clampf(r3r, 0.06f, 0.24f);
            }
            continue;
        }
        int holdCode;
        n = -1;
        if (sscanf(p, "rhold %d%n", &holdCode, &n) == 1
                && trailing_ok(p, n)) {
            if (key_code_valid(holdCode)) {
                right_hold_enabled = 1;
                right_hold_code = holdCode;
                right_held = 0;
            }
            continue;
        }
        int sw, sh, srot;
        n = -1;
        if (sscanf(p, "screen %d %d %d%n", &sw, &sh, &srot, &n) == 3
                && trailing_ok(p, n)) {
            if (sw > 0 && sw <= 20000 && sh > 0 && sh <= 20000
                    && (srot == 0 || srot == 90 || srot == 180 || srot == 270)) {
                screen_w = sw;
                screen_h = sh;
                screen_rotation = srot;
            }
            continue;
        }
        n = -1;
        if (sscanf(p, "screen_width %d%n", &sw, &n) == 1
                && trailing_ok(p, n)) {
            if (sw > 0 && sw <= 20000) screen_w = sw;
            continue;
        }
        n = -1;
        if (sscanf(p, "screen_height %d%n", &sh, &n) == 1
                && trailing_ok(p, n)) {
            if (sh > 0 && sh <= 20000) screen_h = sh;
            continue;
        }
        n = -1;
        if (sscanf(p, "rotation %d%n", &srot, &n) == 1
                && trailing_ok(p, n)) {
            if (srot == 0 || srot == 90 || srot == 180 || srot == 270) {
                screen_rotation = srot;
            }
            continue;
        }
        int version;
        n = -1;
        if (sscanf(p, "version %d%n", &version, &n) == 1
                && trailing_ok(p, n)) {
            if (version < 1 || version > TOUCHMAP_VERSION) {
                fclose(f);
                return 0;
            }
            continue;
        }
    }
    fclose(f);
    for (int i = 0; i <= COMBO_CODE_MAX; i++) combo_mod_down[i] = 0;
    for (int i = 0; i < combo_count; i++) {
        combos[i].active = 0;
        combos[i].down = 0;
        combos[i].slot = -1;
        combos[i].gesture_armed = 0;
        combos[i].gesture_moved = 0;
        combos[i].gesture_tapped = 0;
    }
    combo_stick_index = -1;
    map_count = count;
    return count > 0 || combo_count > 0 || stick_enabled || right_mode != RIGHT_OFF
            || r3_stick_enabled || right_hold_enabled;
}

static void write_pid(void) {
    if (!pid_path[0]) return;
    char tmp[600];
    int written = snprintf(tmp, sizeof(tmp), "%s.tmp", pid_path);
    if (written <= 0 || (size_t)written >= sizeof(tmp)) return;
    int fd = open(tmp, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC | O_NOFOLLOW, 0644);
    if (fd >= 0) {
        char buf[32];
        int n = snprintf(buf, sizeof(buf), "%d\n", getpid());
        ssize_t off = 0;
        int ok = 1;
        while (off < n) {
            ssize_t w = write(fd, buf + off, (size_t)(n - off));
            if (w < 0) {
                if (errno == EINTR) continue;
                ok = 0;
                break;
            }
            off += w;
        }
        if (ok) fchmod(fd, 0644);
        close(fd);
        if (ok && rename(tmp, pid_path) == 0) return;
        unlink(tmp);
    }
    /* Fallback only when atomic rename could not be used. */
    fd = open(pid_path, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC | O_NOFOLLOW, 0644);
    if (fd >= 0) {
        char buf[32];
        int n = snprintf(buf, sizeof(buf), "%d\n", getpid());
        ssize_t ignored = write(fd, buf, (size_t)n);
        (void)ignored;
        fchmod(fd, 0644);
        close(fd);
    }
}

static void remove_pid(void) {
    if (!pid_path[0]) return;
    unlink(pid_path);
    char tmp[600];
    int n = snprintf(tmp, sizeof(tmp), "%s.tmp", pid_path);
    if (n > 0 && (size_t)n < sizeof(tmp)) unlink(tmp);
}

static void on_abs(int code, int value) {
    int is_right_axis = 0;
    int is_stick_axis = 0;
    if (code == right_axis_x) {
        right_raw_x = value;
        is_right_axis = 1;
    } else if (code == right_axis_y) {
        right_raw_y = value;
        is_right_axis = 1;
    }
    if (code == stick_axis_x) {
        stick_raw_x = value;
        is_stick_axis = 1;
    } else if (code == stick_axis_y) {
        stick_raw_y = value;
        is_stick_axis = 1;
    }
    if (is_right_axis || is_stick_axis) combo_update_joysticks();
    if (is_right_axis) {
        if (combo_stick_active() && !r3_zone_active()) {
            right_emit_position();
            return;
        }
        if (right_mode == RIGHT_MOUSE) {
            if (!right_gate_open()) return;
            /* mouse_tick runs from the main loop at its 15 ms cadence */
        } else if (right_mode == RIGHT_AIM) {
            if (aim_debug && code == right_axis_x) {
                fprintf(stderr, "STICK t=%lld axis=%d value=%d\n",
                        now_ms(), code, value);
            }
            if (!right_gate_open()) return;
            if (code == right_axis_x) aim_tick();
        } else if (right_touch_enabled()) {
            if (!right_gate_open()) return;
            right_emit_position();
        }
    }
    if (is_stick_axis) {
        if (stick_enabled) stick_emit_position();
    }
    if (code == ABS_HAT0X) {
        hat_x = value < 0 ? -1 : (value > 0 ? 1 : 0);
        update_hat();
    } else if (code == ABS_HAT0Y) {
        hat_y = value < 0 ? -1 : (value > 0 ? 1 : 0);
        update_hat();
    }
}

static int grab_with_retry(int fd) {
    static const int delays[] = {40, 80, 160, 320, 640, 900};
    for (size_t i = 0; i < sizeof(delays) / sizeof(delays[0]); i++) {
        if (stop_requested) return 0;
        if (ioctl(fd, EVIOCGRAB, 1) == 0) return 1;
        if (errno == EINTR) continue;
        if (errno == EBUSY || errno == EAGAIN) {
            if (stop_requested) return 0;
            sleep_ms(delays[i]);
            continue;
        }
        return 0;
    }
    return 0;
}

static int try_open_controller(const char *preferred, char *actual, size_t size) {
    if (preferred && preferred[0]) {
        int fd = open(preferred, O_RDONLY | O_CLOEXEC);
        if (fd >= 0) {
            snprintf(actual, size, "%s", preferred);
            return fd;
        }
    }
    char discovered[256];
    if (find_controller(discovered, sizeof(discovered))) {
        int fd = open(discovered, O_RDONLY | O_CLOEXEC);
        if (fd >= 0) {
            snprintf(actual, size, "%s", discovered);
            return fd;
        }
    }
    return -1;
}

int main(int argc, char **argv) {
    char config_path[512] = {0};
    char device[256] = {0};
    char active_device[256] = {0};
    int uid_set = 0;
    for (int i = 1; i < argc; i++) {
        if (!strcmp(argv[i], "--config") && i + 1 < argc) {
            snprintf(config_path, sizeof(config_path), "%s", argv[++i]);
        } else if (!strcmp(argv[i], "--pid") && i + 1 < argc) {
            snprintf(pid_path, sizeof(pid_path), "%s", argv[++i]);
        } else if (!strcmp(argv[i], "--device") && i + 1 < argc) {
            snprintf(device, sizeof(device), "%s", argv[++i]);
        } else if (!strcmp(argv[i], "--client") && i + 1 < argc) {
            char *end = NULL;
            long value = strtol(argv[++i], &end, 10);
            if (!end || *end != '\0' || value <= 0 || value > INT_MAX) {
                fprintf(stderr, "invalid --client\n");
                return 2;
            }
            client_pid = (int)value;
        } else if (!strcmp(argv[i], "--uid") && i + 1 < argc) {
            char *end = NULL;
            long long value = strtoll(argv[++i], &end, 10);
            if (end && *end == '\0' && value > 0 && value <= 2000000000LL) {
                peer_uid = (uid_t)value;
                uid_set = 1;
            }
        }
    }
    if (!uid_set || peer_uid == (uid_t)-1) {
        fprintf(stderr, "missing or invalid --uid\n");
        return 2;
    }
    if (!config_path[0] || !load_config(config_path)) {
        fprintf(stderr, "invalid config\n");
        return 2;
    }
    aim_debug = access("/data/local/tmp/aurora_aim_debug", F_OK) == 0;
    key_debug = access("/data/local/tmp/aurora_key_debug", F_OK) == 0;
    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_handler = on_signal;
    sigaction(SIGINT, &sa, NULL);
    sigaction(SIGTERM, &sa, NULL);
    signal(SIGPIPE, SIG_IGN);

    if (!device[0] && !find_controller(device, sizeof(device))) {
        fprintf(stderr, "controller not found\n");
        return 3;
    }
    if (!create_touchscreen()) {
        fprintf(stderr, "uinput touchscreen failed: %s\n", strerror(errno));
        remove_pid();
        return 6;
    }
    if (!verify_virtual_touchscreen(800)) {
        fprintf(stderr, "warning: virtual touch input node not visible yet\n");
    }
    if (right_mode == RIGHT_MOUSE && !create_mouse()) {
        fprintf(stderr, "uinput virtual mouse failed: %s\n", strerror(errno));
        destroy_uinput(&ui_fd, 1);
        remove_pid();
        return 7;
    }
    src_fd = try_open_controller(device, active_device, sizeof(active_device));
    if (src_fd < 0) {
        fprintf(stderr, "open %s: %s\n", device, strerror(errno));
        destroy_uinput(&mouse_fd, mouse_fd >= 0);
        destroy_uinput(&ui_fd, 1);
        remove_pid();
        return 4;
    }
    if (!grab_with_retry(src_fd)) {
        fprintf(stderr, "grab %s: %s\n", active_device, strerror(errno));
        close(src_fd);
        src_fd = -1;
        destroy_uinput(&mouse_fd, mouse_fd >= 0);
        destroy_uinput(&ui_fd, 1);
        remove_pid();
        return 5;
    }
    write_pid();
    fprintf(stderr, "touchmap-ready v%d (%d maps%s%s)\n", TOUCHMAP_VERSION,
            map_count,
            stick_enabled ? ", analog stick" : "",
            right_mode == RIGHT_MOUSE ? ", mouse"
                    : (right_mode == RIGHT_AIM ? ", swipe aim"
                    : (right_mode ? ", right stick" : "")));
    fprintf(stderr, "shortcut bridge %s\n",
            shortcut_connect() ? "connected" : "unavailable");
    if (right_hold_enabled) fprintf(stderr, "R3 gates right stick\n");
    if (r3_stick_enabled) fprintf(stderr, "R3 secondary stick enabled\n");
    if (combo_count) fprintf(stderr, "%d combos loaded\n", combo_count);
    if (screen_w > 0 && screen_h > 0) {
        fprintf(stderr, "screen %dx%d rotation %d\n",
                screen_w, screen_h, screen_rotation);
    }
    if (aim_debug) fprintf(stderr, "aim debug enabled\n");

    long long last_beat = 0;
    long long last_probe = 0;
    long long last_pid_check = now_ms();
    long long reconnect_at = 0;
    int reconnect_attempt = 0;
    while (!stop_requested) {
        long long now = now_ms();

        if (src_fd < 0) {
            if (reconnect_at <= 0) reconnect_at = now + 250;
            if (now >= reconnect_at) {
                char found_dev[256];
                memset(found_dev, 0, sizeof(found_dev));
                int fd = try_open_controller(device, found_dev, sizeof(found_dev));
                if (fd >= 0) {
                    if (grab_with_retry(fd)) {
                        src_fd = fd;
                        snprintf(active_device, sizeof(active_device), "%s", found_dev);
                        reconnect_attempt = 0;
                        reconnect_at = 0;
                        reset_input_state();
                        write_pid();
                        last_beat = now;
                        fprintf(stderr, "controller reconnected: %s\n", active_device);
                    } else {
                        close(fd);
                        reconnect_at = now + 500;
                    }
                } else {
                    reconnect_attempt++;
                    long long delay = 250LL << (reconnect_attempt > 4 ? 4 : reconnect_attempt - 1);
                    if (delay > 2000) delay = 2000;
                    reconnect_at = now + delay;
                }
            }
        }

        if (src_fd >= 0) {
            if (now - last_beat >= 1000) {
                write_pid();
                last_beat = now;
            }
        }
        if (now - last_probe >= 2000) {
            last_probe = now;
            if (shortcut_fd >= 0) {
                char probe;
                ssize_t pr = recv(shortcut_fd, &probe, 1, MSG_DONTWAIT | MSG_PEEK);
                if (pr == 0 || (pr < 0 && errno != EAGAIN
                        && errno != EWOULDBLOCK && errno != EINTR)) {
                    shortcut_close(1);
                }
            }
            if (shortcut_fd < 0) {
                if (!shortcut_connect()) shortcut_log_unavailable("probe");
            }
        }
        shortcut_flush();
        if (client_pid > 0 && now - last_pid_check >= 1000) {
            last_pid_check = now;
            if (kill(client_pid, 0) < 0 && errno == ESRCH) {
                fprintf(stderr, "client process gone; exiting\n");
                break;
            }
        }

        long long tap_next = service_taps(now);
        mouse_tick();
        aim_tick();

        long long timeout = 200;
        if (tap_next >= 0 && tap_next < timeout) timeout = tap_next;
        if (src_fd >= 0 && right_mode == RIGHT_AIM && aim_needs_tick()) {
            long long left = aim_last_ms + 4 - now_ms();
            if (left < 0) left = 0;
            if (left < timeout) timeout = left;
        }
        if (src_fd >= 0 && mouse_needs_tick()) {
            long long left = last_mouse_ms + 15 - now_ms();
            if (left < 0) left = 0;
            if (left < timeout) timeout = left;
        }
        if (src_fd < 0) {
            long long left = reconnect_at - now_ms();
            if (left < 0) left = 0;
            if (left < timeout) timeout = left;
        }
        if (shortcut_fd >= 0 && shortcut_buf_len > 0 && timeout > 10) {
            timeout = 10;
        }
        int poll_timeout = (int)timeout;
        if (poll_timeout < 0) poll_timeout = 0;
        if (poll_timeout > 200) poll_timeout = 200;

        struct pollfd pfd;
        pfd.fd = src_fd;
        pfd.events = POLLIN;
        pfd.revents = 0;
        int pr = poll(&pfd, src_fd >= 0 ? 1 : 0, poll_timeout);
        if (pr < 0) {
            if (errno == EINTR) continue;
            fprintf(stderr, "poll failed: %s\n", strerror(errno));
            sleep_ms(50);
            continue;
        }
        if (pr > 0 && src_fd >= 0) {
            int lost = 0;
            if (pfd.revents & (POLLERR | POLLHUP | POLLNVAL)) {
                lost = 1;
            } else if (pfd.revents & POLLIN) {
                struct input_event ev[64];
                ssize_t n;
                do {
                    n = read(src_fd, ev, sizeof(ev));
                } while (n < 0 && errno == EINTR && !stop_requested);
                if (n > 0) {
                    size_t count = (size_t)n / sizeof(ev[0]);
                    for (size_t i = 0; i < count; i++) {
                        if (ev[i].type == EV_KEY) {
                            handle_key_event(ev[i].code, ev[i].value, 1);
                        } else if (ev[i].type == EV_ABS) {
                            on_abs(ev[i].code, ev[i].value);
                        }
                    }
                } else if (n == 0) {
                    lost = 1;
                } else if (errno != EAGAIN && errno != EWOULDBLOCK
                        && errno != EINTR) {
                    lost = 1;
                }
            }
            if (lost) {
                fprintf(stderr, "controller lost: %s\n", active_device);
                release_all();
                reset_input_state();
                shortcut_release_held();
                shortcut_flush();
                ioctl(src_fd, EVIOCGRAB, 0);
                close(src_fd);
                src_fd = -1;
                remove_pid();
                reconnect_attempt = 0;
                reconnect_at = now_ms() + 250;
            }
        }
    }

    release_all();
    shortcut_release_all();
    destroy_uinput(&mouse_fd, mouse_fd >= 0);
    destroy_uinput(&ui_fd, ui_fd >= 0);
    if (src_fd >= 0) {
        ioctl(src_fd, EVIOCGRAB, 0);
        close(src_fd);
        src_fd = -1;
    }
    remove_pid();
    return 0;
}
