/*
 * Sunmi P1 root bridge for Sunmi Print Server.
 *
 * Loaded via LD_PRELOAD through the P1 root daemon (127.0.0.1:34567) in the
 * system_server SELinux domain as uid 0.  The constructor forks a small daemon that
 * listens on 127.0.0.1:34570 and answers token-authenticated commands from the app:
 *
 *   PING <token>
 *   DISC <token>                 -> IBluetooth.setScanMode(23, 0)
 *   CONFIRM <token> <mac> <var>  -> BluetoothDevice.setPairingConfirmation(true)
 *
 * It talks to Android's bluetooth_manager / IBluetooth binders directly through
 * /dev/binder so no Java runtime or su binary is required.
 */
#define _GNU_SOURCE
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <fcntl.h>
#include <errno.h>
#include <signal.h>
#include <stdint.h>
#include <stdarg.h>
#include <sys/time.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <netinet/in.h>
#include <arpa/inet.h>

typedef uint32_t u32;
typedef uint8_t u8;

struct binder_write_read {
    u32 write_size, write_consumed, write_buffer;
    u32 read_size, read_consumed, read_buffer;
};

struct binder_transaction_data {
    u32 target;
    u32 cookie;
    u32 code;
    u32 flags;
    u32 sender_pid;
    u32 sender_euid;
    u32 data_size;
    u32 offsets_size;
    u32 data_buffer;
    u32 data_offsets;
};

struct flat_binder_object {
    u32 type;
    u32 flags;
    u32 binder;
    u32 cookie;
};

#define BINDER_WRITE_READ       0xc0186201u
#define BINDER_VERSION          0xc0046209u
#define BINDER_SET_MAX_THREADS  0x40046205u

#define BC_TRANSACTION          0x40286300u
#define BC_FREE_BUFFER          0x40086303u

#define BR_REPLY                0x80287203u
#define BR_TRANSACTION          0x80287202u
#define BR_TRANSACTION_COMPLETE 0x00007206u
#define BR_DEAD_REPLY           0x00007205u
#define BR_FAILED_REPLY         0x00007211u
#define BR_ERROR                0x80047200u

#define BINDER_TYPE_BINDER      0x73622a85u
#define BINDER_TYPE_HANDLE      0x73682a85u

#define TXN_GET_SERVICE         1u      /* IServiceManager.getService */
#define TXN_REGISTER_ADAPTER    1u      /* IBluetoothManager.registerAdapter */
#define TXN_SET_SCAN_MODE       11u     /* IBluetooth.setScanMode */
#define TXN_SET_PAIR_CONFIRM    36u     /* IBluetooth.setPairingConfirmation (this ROM adds setPasskeyEx at 35) */

#define DESC_SERVICE_MANAGER    "android.os.IServiceManager"
#define DESC_BT_MANAGER         "android.bluetooth.IBluetoothManager"
#define DESC_BT                 "android.bluetooth.IBluetooth"

static char g_token[128];
static int g_port = 34570;
static const char *LOG_PATH = "/data/local/smprintroot.log";

static void logmsg(const char *fmt, ...)
{
    char buf[512];
    va_list ap;
    va_start(ap, fmt);
    int n = vsnprintf(buf, sizeof(buf) - 2, fmt, ap);
    va_end(ap);
    if (n < 0) return;
    if (n > (int)sizeof(buf) - 2) n = sizeof(buf) - 2;
    buf[n++] = '\n';
    int fd = open(LOG_PATH, O_WRONLY | O_CREAT | O_APPEND, 0644);
    if (fd >= 0) {
        ssize_t w = write(fd, buf, n);
        (void)w;
        close(fd);
    }
}

static void on_alarm(int sig)
{
    (void)sig;
}

static int binder_bwr(int fd, void *wb, u32 ws, void *rb, u32 rs)
{
    struct binder_write_read bwr;
    memset(&bwr, 0, sizeof(bwr));
    bwr.write_size = ws;
    bwr.write_buffer = (u32)(uintptr_t)wb;
    bwr.read_size = rs;
    bwr.read_buffer = (u32)(uintptr_t)rb;
    if (ioctl(fd, BINDER_WRITE_READ, &bwr) < 0) return -1;
    return (int)bwr.read_consumed;
}

static int put_string16(u8 *d, int off, const char *str)
{
    int i, n = strlen(str);
    *(u32 *)(d + off) = (u32)n;
    off += 4;
    for (i = 0; i < n; i++) {
        d[off++] = (u8)str[i];
        d[off++] = 0;
    }
    d[off++] = 0;
    d[off++] = 0;
    while (off & 3) d[off++] = 0;
    return off;
}

static int put_token(u8 *d, int off, const char *desc)
{
    *(u32 *)(d + off) = 0; /* strict mode policy */
    off += 4;
    return put_string16(d, off, desc);
}

static void binder_free_buffer(int fd, u32 ptr)
{
    u32 w[2];
    w[0] = BC_FREE_BUFFER;
    w[1] = ptr;
    if (fd >= 0) binder_bwr(fd, w, sizeof(w), NULL, 0);
}

/* Perform a synchronous binder transaction.  Reply payload is copied into
 * reply_data (if non-NULL) and the reply offsets array into reply_offsets.
 * Returns 0 on success (even if the Java exception code is non-zero; stored in
 * *exception), -1 on binder failure. */
static int binder_transact(int fd, u32 handle, u32 code,
                           const u8 *data, u32 data_size,
                           const u32 *offsets, u32 offsets_size,
                           u8 *reply_data, u32 *reply_size,
                           u32 *reply_offsets, u32 *reply_offsets_size,
                           u32 *exception)
{
    struct {
        u32 cmd;
        struct binder_transaction_data t;
    } __attribute__((packed)) w;
    u8 rbuf[1024];
    int got = 0, rc = -1;
    int tries;

    memset(&w, 0, sizeof(w));
    w.cmd = BC_TRANSACTION;
    w.t.target = handle;
    w.t.code = code;
    w.t.data_size = data_size;
    w.t.data_buffer = (u32)(uintptr_t)data;
    w.t.offsets_size = offsets_size;
    w.t.data_offsets = (u32)(uintptr_t)offsets;

    if (binder_bwr(fd, &w, sizeof(w), NULL, 0) < 0) {
        logmsg("binder write txn handle=%u code=%u failed errno=%d", handle, code, errno);
        return -1;
    }

    for (tries = 0; tries < 8; tries++) {
        int n, i;
        memset(rbuf, 0, sizeof(rbuf));
        alarm(5);
        n = binder_bwr(fd, NULL, 0, rbuf, sizeof(rbuf));
        alarm(0);
        if (n <= 0) {
            logmsg("binder read txn code=%u n=%d errno=%d", code, n, errno);
            return -1;
        }
        for (i = 0; i + 4 <= n; ) {
            u32 cmd = *(u32 *)(rbuf + i);
            if (cmd == BR_REPLY || cmd == BR_TRANSACTION) {
                struct binder_transaction_data *r = (struct binder_transaction_data *)(rbuf + i + 4);
                if (cmd == BR_REPLY) {
                    u32 rsz = r->data_size;
                    if (rsz > *reply_size) rsz = *reply_size;
                    if (reply_data && r->data_buffer) memcpy(reply_data, (void *)(uintptr_t)r->data_buffer, rsz);
                    *reply_size = r->data_size;
                    if (reply_offsets && reply_offsets_size) {
                        u32 osz = r->offsets_size;
                        if (osz > *reply_offsets_size) osz = *reply_offsets_size;
                        if (r->data_offsets) memcpy(reply_offsets, (void *)(uintptr_t)r->data_offsets, osz);
                        *reply_offsets_size = r->offsets_size;
                    }
                    if (exception) {
                        *exception = (r->data_size >= 4) ? *(u32 *)(uintptr_t)r->data_buffer : 1;
                    }
                    binder_free_buffer(fd, r->data_buffer);
                    got = 1;
                } else {
                    /* incoming one-way callback (e.g. onBluetoothServiceUp): drop it */
                    binder_free_buffer(fd, r->data_buffer);
                }
                i += 4 + 40;
            } else if (cmd == BR_DEAD_REPLY || cmd == BR_FAILED_REPLY || cmd == BR_ERROR) {
                logmsg("binder txn code=%u got failure cmd=0x%08x", code, cmd);
                return -1;
            } else if (cmd == BR_TRANSACTION_COMPLETE) {
                i += 4;
            } else {
                /* Other command (refcounts, spawn looper, ...): skip header + payload. */
                u32 sz = (cmd >> 16) & 0x3fff;
                i += 4 + sz;
            }
            if (got) { rc = 0; break; }
        }
        if (got) break;
    }
    return rc;
}

static int binder_open_client(void)
{
    int fd = open("/dev/binder", O_RDWR);
    if (fd < 0) return -1;
    void *m = mmap(NULL, 1024 * 1024, PROT_READ, MAP_PRIVATE | MAP_NORESERVE, fd, 0);
    if (m == MAP_FAILED) {
        close(fd);
        return -1;
    }
    int ver = 0;
    ioctl(fd, BINDER_VERSION, &ver);
    u32 maxthreads = 0;
    ioctl(fd, BINDER_SET_MAX_THREADS, &maxthreads);
    return fd;
}

static u32 svc_get(int fd, const char *name)
{
    u8 data[256];
    u8 rdata[256];
    u32 roffs[8];
    u32 rsize = sizeof(rdata), roffsz = sizeof(roffs), exc = 1;
    u32 handle = 0;
    int off = 0;
    off = put_token(data, off, DESC_SERVICE_MANAGER);
    off = put_string16(data, off, name);
    if (binder_transact(fd, 0, TXN_GET_SERVICE, data, off, NULL, 0,
                        rdata, &rsize, roffs, &roffsz, &exc) != 0) return 0;
    /* The C service manager replies with just the flat binder object (no exception int). */
    if (roffsz < 4) {
        logmsg("getService(%s): no binder object in reply (rsize=%u roffsz=%u)", name, rsize, roffsz);
        return 0;
    }
    u32 ro = roffs[0];
    if (ro + 12 > rsize) return 0;
    u32 type = *(u32 *)(rdata + ro);
    if (type != BINDER_TYPE_HANDLE && type != BINDER_TYPE_BINDER) return 0;
    handle = *(u32 *)(rdata + ro + 8);
    return handle;
}

static u32 g_bt_handle = 0;
static int g_bt_fd = -1;
static int g_dummy_cookie;

static u32 bt_get_handle(int *out_fd)
{
    if (g_bt_handle != 0 && g_bt_fd >= 0) {
        *out_fd = g_bt_fd;
        return g_bt_handle;
    }
    int fd = binder_open_client();
    if (fd < 0) {
        logmsg("open binder failed: %d", errno);
        return 0;
    }
    u32 mgr = svc_get(fd, "bluetooth_manager");
    if (mgr == 0) {
        logmsg("bluetooth_manager service not found");
        close(fd);
        return 0;
    }
    /* registerAdapter(callback) */
    u8 data[256];
    u32 offs[1];
    u8 rdata[256];
    u32 roffs[8];
    u32 rsize = sizeof(rdata), roffsz = sizeof(roffs), exc = 1;
    int off = 0;
    off = put_token(data, off, DESC_BT_MANAGER);
    off = (off + 3) & ~3;
    offs[0] = off;
    struct flat_binder_object *obj = (struct flat_binder_object *)(data + off);
    obj->type = BINDER_TYPE_BINDER;
    obj->flags = 0;
    obj->binder = (u32)(uintptr_t)&g_dummy_cookie;
    obj->cookie = (u32)(uintptr_t)&g_dummy_cookie;
    off += sizeof(struct flat_binder_object);

    if (binder_transact(fd, mgr, TXN_REGISTER_ADAPTER, data, off, offs, sizeof(u32),
                        rdata, &rsize, roffs, &roffsz, &exc) != 0) {
        logmsg("registerAdapter txn failed");
        close(fd);
        return 0;
    }
    if (exc != 0) {
        logmsg("registerAdapter exception %u", exc);
        close(fd);
        return 0;
    }
    if (roffsz < 4) {
        logmsg("registerAdapter returned null");
        close(fd);
        return 0;
    }
    u32 ro = roffs[0];
    if (ro + 16 > rsize) {
        close(fd);
        return 0;
    }
    u32 type = *(u32 *)(rdata + ro);
    u32 bt = *(u32 *)(rdata + ro + 8);
    if ((type != BINDER_TYPE_HANDLE && type != BINDER_TYPE_BINDER) || bt == 0) {
        logmsg("registerAdapter bad handle type=%x", type);
        close(fd);
        return 0;
    }
    g_bt_handle = bt;
    g_bt_fd = fd;
    *out_fd = fd;
    logmsg("IBluetooth handle=%u", bt);
    return bt;
}

static void bt_reset_handle(void)
{
    if (g_bt_fd >= 0) close(g_bt_fd);
    g_bt_fd = -1;
    g_bt_handle = 0;
}

static int bt_call_scan_mode(int mode, int duration)
{
    u8 data[128];
    int attempt;
    for (attempt = 0; attempt < 2; attempt++) {
        int fd = -1;
        u32 bt = bt_get_handle(&fd);
        if (bt == 0) { bt_reset_handle(); continue; }
        u8 rdata[64];
        u32 rsize = sizeof(rdata), exc = 1;
        int off = 0;
        off = put_token(data, off, DESC_BT);
        *(u32 *)(data + off) = (u32)mode; off += 4;
        *(u32 *)(data + off) = (u32)duration; off += 4;
        if (binder_transact(fd, bt, TXN_SET_SCAN_MODE, data, off, NULL, 0,
                            rdata, &rsize, NULL, NULL, &exc) != 0) {
            bt_reset_handle();
            continue;
        }
        if (exc != 0) {
            logmsg("setScanMode exception %u (attempt %d)", exc, attempt);
            bt_reset_handle();
            continue;
        }
        return (rsize >= 8) ? (int)*(u32 *)(rdata + 4) : 0;
    }
    return -1;
}

static int bt_call_confirm(const char *mac)
{
    u8 data[128];
    int attempt;
    for (attempt = 0; attempt < 2; attempt++) {
        int fd = -1;
        u32 bt = bt_get_handle(&fd);
        if (bt == 0) { bt_reset_handle(); continue; }
        u8 rdata[64];
        u32 rsize = sizeof(rdata), exc = 1;
        int off = 0;
        off = put_token(data, off, DESC_BT);
        *(u32 *)(data + off) = 1; off += 4; /* device != null */
        off = put_string16(data, off, mac);
        *(u32 *)(data + off) = 1; off += 4; /* accept = true */
        if (binder_transact(fd, bt, TXN_SET_PAIR_CONFIRM, data, off, NULL, 0,
                            rdata, &rsize, NULL, NULL, &exc) != 0) {
            bt_reset_handle();
            continue;
        }
        if (exc != 0) {
            logmsg("setPairingConfirmation exception %u (attempt %d)", exc, attempt);
            bt_reset_handle();
            continue;
        }
        return (rsize >= 8) ? (int)*(u32 *)(rdata + 4) : 0;
    }
    return -1;
}

/* ------------------------------------------------------------------------- */

static void handle_client(int cfd)
{
    char line[256];
    int n = 0;
    while (n < (int)sizeof(line) - 1) {
        char c;
        int r = (int)read(cfd, &c, 1);
        if (r <= 0) break;
        if (c == '\n') break;
        if (c != '\r') line[n++] = c;
    }
    line[n] = 0;
    char *cmd = line;
    char *tok = strchr(line, ' ');
    if (!tok) {
        const char *resp = "ERR bad\n";
        ssize_t w = write(cfd, resp, strlen(resp)); (void)w;
        return;
    }
    *tok++ = 0;
    char *rest = strchr(tok, ' ');
    if (rest) *rest++ = 0;

    if (strcmp(tok, g_token) != 0) {
        const char *resp = "ERR auth\n";
        ssize_t w = write(cfd, resp, strlen(resp)); (void)w;
        return;
    }

    char resp[160];
    if (strcmp(cmd, "PING") == 0) {
        snprintf(resp, sizeof(resp), "OK PONG uid=%d\n", (int)getuid());
    } else if (strcmp(cmd, "DISC") == 0) {
        int r = bt_call_scan_mode(23, 0);
        snprintf(resp, sizeof(resp), "OK DISC %d\n", r);
        logmsg("DISC -> %d", r);
    } else if (strcmp(cmd, "CONFIRM") == 0) {
        if (!rest) {
            snprintf(resp, sizeof(resp), "ERR args\n");
        } else {
            char *var = strchr(rest, ' ');
            if (var) *var++ = 0;
            int variant = var ? atoi(var) : -1;
            if (variant == 2 || variant == 3) {
                int r = 0;
                int attempt = 0;
                /* The SSP request broadcast can arrive a few ms before the remote
                 * device's bond state is visible as BOND_BONDING here.  Retry briefly. */
                for (attempt = 1; attempt <= 6 && r == 0; attempt++) {
                    r = bt_call_confirm(rest);
                    if (r == 0 && attempt < 6) usleep(100000);
                }
                snprintf(resp, sizeof(resp), "OK CONFIRM %d\n", r);
                logmsg("CONFIRM %s v%d -> %d (attempts %d)", rest, variant, r, attempt - 1);
            } else {
                snprintf(resp, sizeof(resp), "OK SKIP variant=%d\n", variant);
            }
        }
    } else {
        snprintf(resp, sizeof(resp), "ERR unknown\n");
    }
    ssize_t w = write(cfd, resp, strlen(resp));
    (void)w;
}

static void run_server(void)
{
    int sfd = socket(AF_INET, SOCK_STREAM, 0);
    if (sfd < 0) return;
    int one = 1;
    setsockopt(sfd, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));
    struct sockaddr_in addr;
    memset(&addr, 0, sizeof(addr));
    addr.sin_family = AF_INET;
    addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    addr.sin_port = htons((uint16_t)g_port);
    if (bind(sfd, (struct sockaddr *)&addr, sizeof(addr)) < 0) {
        logmsg("bind port %d failed: %d", g_port, errno);
        close(sfd);
        return;
    }
    if (listen(sfd, 4) < 0) {
        logmsg("listen failed: %d", errno);
        close(sfd);
        return;
    }
    {
        int pfd = open("/data/local/smprintroot.pid", O_WRONLY | O_CREAT | O_TRUNC, 0644);
        if (pfd >= 0) {
            char pb[32];
            int pn = snprintf(pb, sizeof(pb), "%d\n", (int)getpid());
            ssize_t w = write(pfd, pb, pn); (void)w;
            close(pfd);
        }
    }
    logmsg("daemon ready port=%d uid=%d pid=%d", g_port, (int)getuid(), (int)getpid());
    signal(SIGCHLD, SIG_IGN);
    signal(SIGPIPE, SIG_IGN);
    for (;;) {
        int cfd = accept(sfd, NULL, NULL);
        if (cfd < 0) {
            if (errno == EINTR) continue;
            usleep(50000);
            continue;
        }
        struct timeval tv;
        tv.tv_sec = 10;
        tv.tv_usec = 0;
        setsockopt(cfd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
        handle_client(cfd);
        close(cfd);
    }
}

__attribute__((constructor)) static void smroot_init(void)
{
    const char *launch = getenv("SMROOT_LAUNCH");
    const char *token = getenv("SMROOT_TOKEN");
    const char *port = getenv("SMROOT_PORT");
    if (!launch || strcmp(launch, "1") != 0 || !token || !token[0]) return;
    strncpy(g_token, token, sizeof(g_token) - 1);
    g_token[sizeof(g_token) - 1] = 0;
    if (port) g_port = atoi(port);
    if (g_port <= 0 || g_port > 65535) g_port = 34570;

    /* Never propagate LD_PRELOAD / launch vars to the host binary (logcat). */
    unsetenv("LD_PRELOAD");
    unsetenv("SMROOT_LAUNCH");
    unsetenv("SMROOT_TOKEN");
    unsetenv("SMROOT_PORT");

    pid_t pid = fork();
    if (pid < 0) return;
    if (pid == 0) {
        setsid();
        int devnull = open("/dev/null", O_RDWR);
        if (devnull >= 0) {
            dup2(devnull, 0);
            dup2(devnull, 1);
            dup2(devnull, 2);
            if (devnull > 2) close(devnull);
        }
        struct sigaction sa;
        memset(&sa, 0, sizeof(sa));
        sa.sa_handler = on_alarm;
        sigaction(SIGALRM, &sa, NULL);
        run_server();
        _exit(0);
    }
}
