/*
 * evinjectd - resident evdev key injector for Ganesh TV Remote.
 *
 * Usage:
 *   evinjectd sup  <input-node> <fifo> <pidfile> <nodefile> <suppidfile>
 *       Supervisor: daemonizes itself (own session, stdio to /dev/null)
 *       and loops { recreate FIFO; run daemon child; sleep 1 }. The
 *       launching shell command returns immediately (parent exits), and
 *       the supervisor survives ADB shell/socket teardown because it is
 *       in its own session. Phone kills it via the sup pidfile.
 *   evinjectd run  <input-node> <fifo> <pidfile> <nodefile>
 *       The key injector itself (see below). Also the default mode when
 *       argv[1] is an input node path (back-compat with the shell
 *       supervisor used during development).
 *
 * Opens the input node once and a FIFO (O_RDWR, never blocks peers).
 * Reads newline commands from the FIFO and writes Linux input events
 * (32-bit input_event, 16 bytes) directly to the device:
 *   "<code>\n"        tap (press+release) of evdev code
 *   "D <code>\n"      press only        "U <code>\n"  release only
 *   "L <code> <ms>\n" long-press for ms milliseconds
 *
 * The phone sends commands with the shell builtin:
 *   echo 22 <>/data/local/tmp/evinject.fifo
 * (O_RDWR open never blocks even if this daemon just died; a
 * supervisor loop relaunches us and recreates the FIFO, discarding
 * any stale queued keys.)
 *
 * Exit codes: 1 bad args/open failure (supervisor retries).
 * This process is a one-trick writing loop: no allocation or parsing
 * beyond sscanf per line, so it should effectively never crash.
 */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <fcntl.h>
#include <signal.h>
#include <stdint.h>
#include <errno.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <sys/ioctl.h>
#include <linux/uinput.h>

#define EV_MOUSEFILE "/data/local/tmp/evinjectd.mouse"

static int evfd = -1;

/* Build one 16-byte little-endian input_event at dst. */
static void put_event(uint8_t *dst, uint16_t type, uint16_t code, int32_t val) {
    memset(dst, 0, 16);
    dst[8] = (uint8_t)(type & 0xff);
    dst[9] = (uint8_t)((type >> 8) & 0xff);
    dst[10] = (uint8_t)(code & 0xff);
    dst[11] = (uint8_t)((code >> 8) & 0xff);
    dst[12] = (uint8_t)(val & 0xff);
    dst[13] = (uint8_t)((val >> 8) & 0xff);
    dst[14] = (uint8_t)((val >> 16) & 0xff);
    dst[15] = (uint8_t)((val >> 24) & 0xff);
}

static void write_all(const uint8_t *buf, int len) {
    while (len > 0) {
        ssize_t w = write(evfd, buf, len);
        if (w <= 0) return; /* device gone: drop key, supervisor restarts us if we die */
        buf += w;
        len -= (int)w;
    }
}

static void ev_down(uint16_t code) {
    uint8_t buf[32];
    put_event(buf, 1, code, 1);      /* EV_KEY press */
    put_event(buf + 16, 0, 0, 0);    /* EV_SYN */
    write_all(buf, 32);
}

static void ev_up(uint16_t code) {
    uint8_t buf[32];
    put_event(buf, 1, code, 0);      /* EV_KEY release */
    put_event(buf + 16, 0, 0, 0);    /* EV_SYN */
    write_all(buf, 32);
}

static void ev_tap(uint16_t code) {
    uint8_t buf[64];
    put_event(buf, 1, code, 1);
    put_event(buf + 16, 0, 0, 0);
    put_event(buf + 32, 1, code, 0);
    put_event(buf + 48, 0, 0, 0);
    write_all(buf, 64); /* single write: atomic tap */
}

/* ---- virtual mouse (uinput) for the phone mouse-pad ---- */
static int mouse_fd = -1;

static int mouse_abs_ok = 0;

static int create_mouse(void) {
    int fd = open("/dev/uinput", O_WRONLY | O_NONBLOCK);
    if (fd < 0) return -1;
    ioctl(fd, UI_SET_EVBIT, EV_KEY);
    ioctl(fd, UI_SET_EVBIT, EV_REL);
    ioctl(fd, UI_SET_EVBIT, EV_ABS);
    ioctl(fd, UI_SET_KEYBIT, BTN_LEFT);
    ioctl(fd, UI_SET_KEYBIT, BTN_RIGHT);
    ioctl(fd, UI_SET_RELBIT, REL_X);
    ioctl(fd, UI_SET_RELBIT, REL_Y);
    ioctl(fd, UI_SET_RELBIT, REL_WHEEL);
    ioctl(fd, UI_SET_RELBIT, REL_HWHEEL);
    int abs_ok = 0;
    if (ioctl(fd, UI_SET_ABSBIT, ABS_X) == 0 && ioctl(fd, UI_SET_ABSBIT, ABS_Y) == 0) {
        abs_ok = 1;
    }
    struct uinput_user_dev u;
    memset(&u, 0, sizeof(u));
    snprintf(u.name, sizeof(u.name), "GaneshTVRemote Mouse");
    u.id.bustype = BUS_USB;
    u.id.vendor = 0x1234;
    u.id.product = 0x0001;
    u.id.version = 1;
    u.absmax[ABS_X] = 1279;
    u.absmax[ABS_Y] = 719;
    if (write(fd, &u, sizeof(u)) != (ssize_t)sizeof(u)) { close(fd); return -1; }
    if (ioctl(fd, UI_DEV_CREATE) < 0) { close(fd); return -1; }
    mouse_abs_ok = abs_ok;
    return fd;
}

static void mouse_write(const uint8_t *buf, int len) {
    if (mouse_fd < 0) return;
    while (len > 0) {
        ssize_t w = write(mouse_fd, buf, len);
        if (w <= 0) return;
        buf += w;
        len -= (int)w;
    }
}

static void mouse_move(int dx, int dy) {
    /* Pace large deltas as <=12px chunks ~2ms apart: one huge REL event
     * makes Android's pointer acceleration overshoot wildly. */
    int adx = dx < 0 ? -dx : dx;
    int ady = dy < 0 ? -dy : dy;
    int steps = adx > ady ? adx : ady;
    steps = (steps + 11) / 12;
    if (steps < 1) steps = 1;
    int prevx = 0, prevy = 0;
    for (int i = 1; i <= steps; i++) {
        int cx = (int)((long)dx * i / steps) - prevx;
        int cy = (int)((long)dy * i / steps) - prevy;
        prevx += cx;
        prevy += cy;
        uint8_t buf[48];
        put_event(buf, EV_REL, REL_X, cx);
        put_event(buf + 16, EV_REL, REL_Y, cy);
        put_event(buf + 32, EV_SYN, 0, 0);
        mouse_write(buf, 48);
        if (i < steps) usleep(2000);
    }
}

static void mouse_abs(int x, int y) {
    uint8_t buf[48];
    put_event(buf, EV_ABS, ABS_X, x);
    put_event(buf + 16, EV_ABS, ABS_Y, y);
    put_event(buf + 32, EV_SYN, 0, 0);
    mouse_write(buf, 48);
}

static void mouse_down(uint16_t btn) {
    uint8_t buf[32];
    put_event(buf, EV_KEY, btn, 1);
    put_event(buf + 16, EV_SYN, 0, 0);
    mouse_write(buf, 32);
}

static void mouse_up(uint16_t btn) {
    uint8_t buf[32];
    put_event(buf, EV_KEY, btn, 0);
    put_event(buf + 16, EV_SYN, 0, 0);
    mouse_write(buf, 32);
}

static void mouse_click(uint16_t btn) {
    uint8_t buf[64];
    put_event(buf, EV_KEY, btn, 1);
    put_event(buf + 16, EV_SYN, 0, 0);
    put_event(buf + 32, EV_KEY, btn, 0);
    put_event(buf + 48, EV_SYN, 0, 0);
    mouse_write(buf, 64);
}

static void mouse_wheel(int n) {
    uint8_t buf[32];
    put_event(buf, EV_REL, REL_WHEEL, n);
    put_event(buf + 16, EV_SYN, 0, 0);
    mouse_write(buf, 32);
}

static void handle_line(const char *line) {
    char cmd = 0;
    int code = -1, ms = 0;
    /* Mouse-pad commands (single letter, no evdev keycode involved). */
    if (line[0] == 'A') {
        int x = 0, y = 0;
        if (sscanf(line + 1, "%d %d", &x, &y) == 2) mouse_abs(x, y);
        return;
    }
    if (line[0] == 'P') {
        int x = 0, y = 0;
        if (sscanf(line + 1, "%d %d", &x, &y) == 2) {
            mouse_abs(x, y);
            mouse_down(BTN_LEFT);
        }
        return;
    }
    if (line[0] == 'E') { mouse_up(BTN_LEFT); return; }
    if (line[0] == 'M') {
        int dx = 0, dy = 0;
        if (sscanf(line + 1, "%d %d", &dx, &dy) == 2) mouse_move(dx, dy);
        return;
    }
    if (line[0] == 'C') { mouse_click(BTN_LEFT); return; }
    if (line[0] == 'R') { mouse_click(BTN_RIGHT); return; }
    if (line[0] == 'W') {
        int n = 0;
        if (sscanf(line + 1, "%d", &n) == 1) mouse_wheel(n);
        return;
    }
    if (sscanf(line, "%d", &code) == 1 && code >= 0 && code < 65536) {
        ev_tap((uint16_t)code);
        return;
    }
    if (sscanf(line, " %c %d %d", &cmd, &code, &ms) >= 2 && code >= 0 && code < 65536) {
        if (cmd == 'D') {
            ev_down((uint16_t)code);
        } else if (cmd == 'U') {
            ev_up((uint16_t)code);
        } else if (cmd == 'L') {
            if (ms <= 0 || ms > 10000) ms = 600;
            ev_down((uint16_t)code);
            usleep((useconds_t)ms * 1000);
            ev_up((uint16_t)code);
        }
    }
    /* anything else: ignore */
}

static void write_file(const char *path, const char *content) {
    int fd = open(path, O_WRONLY | O_CREAT | O_TRUNC, 0644);
    if (fd < 0) return;
    ssize_t w = write(fd, content, strlen(content));
    (void)w;
    close(fd);
}

static int run_daemon(const char *node, const char *fifo,
                      const char *pidfile, const char *nodefile);

static int sup_main(const char *self, const char *node, const char *fifo,
                    const char *pidfile, const char *nodefile,
                    const char *suppidfile) {
    /* Daemonize: fork, setsid, fork again; stdio to /dev/null. The
     * original process exits at once so the launching shell finishes
     * immediately; the supervisor proper runs in its own session. */
    if (fork() > 0) return 0;
    if (setsid() < 0) return 1;
    if (fork() > 0) return 0;
    signal(SIGHUP, SIG_IGN);
    signal(SIGPIPE, SIG_IGN);
    int devnull = open("/dev/null", O_RDWR);
    if (devnull >= 0) {
        dup2(devnull, 0);
        dup2(devnull, 1);
        dup2(devnull, 2);
        if (devnull > 2) close(devnull);
    }
    if (suppidfile) {
        char buf[32];
        snprintf(buf, sizeof(buf), "%d\n", (int)getpid());
        write_file(suppidfile, buf);
    }
    for (;;) {
        /* Keep an existing FIFO inode across daemon restarts: the phone's
         * persistent ADB shell holds it open on fd 3 (one open per shell
         * session instead of open+echo+close per key). Unlink/recreate
         * would strand that fd on an unlinked pipe and silently eat keys
         * until the phone next restarts the chain. Queued bytes in the
         * pipe survive a daemon restart and run when the child starts. */
        if (access(fifo, F_OK) != 0) mkfifo(fifo, 0666);
        pid_t pid = fork();
        if (pid == 0) {
            execl(self, self, "run", node, fifo,
                  pidfile ? pidfile : "", nodefile ? nodefile : "",
                  (char *)NULL);
            _exit(127);
        }
        if (pid > 0) {
            int status = 0;
            while (waitpid(pid, &status, 0) < 0 && errno == EINTR) { }
        }
        sleep(1);
    }
}

static int run_daemon(const char *node, const char *fifo,
                      const char *pidfile, const char *nodefile) {

    /* Best effort: nudge our scheduling priority so a busy TV (app
     * scans, media indexing) can't starve key injection. Needs
     * privilege on some builds; failure is ignored. */
    if (nice(-5) == -1) { /* fall through at normal priority */ }

    signal(SIGPIPE, SIG_IGN);
    signal(SIGHUP, SIG_IGN);

    evfd = open(node, O_WRONLY);
    if (evfd < 0) return 1;

    int ffd = open(fifo, O_RDWR);
    if (ffd < 0) return 1;

    if (pidfile) {
        char buf[32];
        snprintf(buf, sizeof(buf), "%d\n", (int)getpid());
        write_file(pidfile, buf);
    }
    if (nodefile) {
        char buf[128];
        snprintf(buf, sizeof(buf), "%s\n", node);
        write_file(nodefile, buf);
    }

    /* Best-effort virtual mouse; phone checks EV_MOUSEFILE for "ok".
     * (ABS axes are set up above but Android 10's CursorInputMapper ignores
     * them for mouse-class devices — verified on-TV — so abs is not advertised.) */
    mouse_fd = create_mouse();
    (void)mouse_abs_ok;
    write_file(EV_MOUSEFILE, mouse_fd >= 0 ? "ok\n" : "fail\n");

    char rbuf[512];
    char line[128];
    int llen = 0;
    for (;;) {
        ssize_t r = read(ffd, rbuf, sizeof(rbuf));
        if (r < 0) {
            if (errno == EINTR) continue;
            return 1;
        }
        if (r == 0) continue; /* RDWR fd: EOF should not happen */
        for (ssize_t i = 0; i < r; i++) {
            char c = rbuf[i];
            if (c == '\n') {
                line[llen] = '\0';
                handle_line(line);
                llen = 0;
            } else if (llen < (int)sizeof(line) - 1) {
                line[llen++] = c;
            }
        }
    }
}

int main(int argc, char **argv) {
    if (argc >= 2 && strcmp(argv[1], "sup") == 0) {
        if (argc < 4) return 1;
        return sup_main(argv[0],
                        argv[2], argv[3],
                        argc > 4 ? argv[4] : NULL,
                        argc > 5 ? argv[5] : NULL,
                        argc > 6 ? argv[6] : NULL);
    }
    int off = (argc >= 2 && strcmp(argv[1], "run") == 0) ? 1 : 0;
    if (argc < 3 + off) return 1;
    return run_daemon(argv[1 + off], argv[2 + off],
                      argc > 3 + off ? argv[3 + off] : NULL,
                      argc > 4 + off ? argv[4 + off] : NULL);
}
