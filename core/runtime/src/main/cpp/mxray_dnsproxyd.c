// Per-UID /dev/socket/dnsproxyd proxy for root-mode FakeDNS.
//
// Usage:
//   libmxraydns.so run <policy_file> <ready_file>
//   libmxraydns.so cleanup
//
// Enters PID 1's mount namespace so mount propagation reaches every running and future app,
// creates a matching listening socket at /dev/socket/.mxray_proxy_dnsproxyd, forks the worker
// into its own private /dev mount namespace so the worker's /dev/socket/dnsproxyd stays
// permanently connected to real netd, and then bind-mounts the proxy socket over
// /dev/socket/dnsproxyd in PID 1's mount namespace. A lightweight supervisor parent watches the
// worker child and unconditionally detaches the mount on SIGTERM, SIGINT, or unexpected worker exit.
//
// For bypassed UIDs, MaterialXray itself, non-app system UIDs, single-label names, numeric IPs,
// other-VPN netIds, or unsupported commands, connections are spliced transparently to real netd.
// For proxied app UIDs, getaddrinfo, resnsend, and gethostbyname are answered via Xray's loopback
// UDP DNS inbound (127.0.0.1:<port>).

#define _GNU_SOURCE
#include <arpa/inet.h>
#include <ctype.h>
#include <errno.h>
#include <fcntl.h>
#include <netdb.h>
#include <netinet/in.h>
#include <poll.h>
#include <pthread.h>
#include <sched.h>
#include <signal.h>
#include <stdatomic.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>
#include <sys/mount.h>
#include <sys/prctl.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/time.h>
#include <sys/types.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <sys/xattr.h>
#include <time.h>
#include <unistd.h>

#define AID_INET 3003
#define PER_USER_RANGE 100000U

#ifdef SYS_setresuid32
#define MX_SYS_SETRESUID SYS_setresuid32
#define MX_SYS_SETRESGID SYS_setresgid32
#define MX_SYS_SETGROUPS SYS_setgroups32
#else
#define MX_SYS_SETRESUID SYS_setresuid
#define MX_SYS_SETRESGID SYS_setresgid
#define MX_SYS_SETGROUPS SYS_setgroups
#endif
#define APP_ID_MIN 10000U
#define APP_ID_MAX 99999U

#define REAL_DNSPROXYD "/dev/socket/dnsproxyd"
#define LEGACY_SAVED_REAL_DNSPROXYD "/dev/socket/.mxray_real_dnsproxyd"
#define PROXY_DNSPROXYD "/dev/socket/.mxray_proxy_dnsproxyd"
#define DEFAULT_SECONTEXT "u:object_r:dnsproxyd_socket:s0"

#define DNS_PROXY_QUERY_RESULT 222
#define DNS_PROXY_OPERATION_FAILED 401

#define MAX_CMD_LEN 4096
#define MAX_DNS_PACKET 4096
#define MAX_IPS_PER_FAMILY 32
#define MAX_CONCURRENT_CONNS 128
#define WORKER_STACK_BYTES (256 * 1024)
#define DNS_RETRY_MS 1500
#define DNS_TOTAL_TIMEOUT_MS 4000
#define SPLICE_IDLE_TIMEOUT_MS 30000
#define CLIENT_IO_TIMEOUT_SEC 5

#define DNS_TYPE_A 1
#define DNS_TYPE_CNAME 5
#define DNS_TYPE_AAAA 28
#define DNS_CLASS_IN 1

typedef struct {
    int active;
    uint16_t port;
    int ipv6;
    uint32_t app_uid;
    uint32_t other_vpn_netid;
    uint32_t *profiles;
    size_t profile_count;
    uint32_t *bypass_uids;
    size_t bypass_count;
    uint32_t *block_uids;
    size_t block_count;
} policy_t;

typedef struct {
    int is_proxied;
    int is_blocked;
    uint16_t port;
    int ipv6;
    uint32_t other_vpn_netid;
} conn_policy_t;

static pthread_rwlock_t g_policy_lock = PTHREAD_RWLOCK_INITIALIZER;
static policy_t g_policy = {0};
static const char *g_policy_path = NULL;
static gid_t g_dnsproxyd_gid = AID_INET;
static dev_t g_proxy_dev = 0;
static ino_t g_proxy_ino = 0;

static volatile sig_atomic_t g_stop = 0;
static volatile sig_atomic_t g_reload = 0;
static atomic_int g_active_workers = 0;
static atomic_uint g_dns_txid = 1;

static void on_stop_signal(int sig) {
    (void) sig;
    g_stop = 1;
}

static void on_reload_signal(int sig) {
    (void) sig;
    g_reload = 1;
}

static int install_signal_handlers(void) {
    signal(SIGPIPE, SIG_IGN);

    struct sigaction sa_stop;
    memset(&sa_stop, 0, sizeof(sa_stop));
    sa_stop.sa_handler = on_stop_signal;
    if (sigaction(SIGTERM, &sa_stop, NULL) < 0) return -1;
    if (sigaction(SIGINT, &sa_stop, NULL) < 0) return -1;

    struct sigaction sa_reload;
    memset(&sa_reload, 0, sizeof(sa_reload));
    sa_reload.sa_handler = on_reload_signal;
    if (sigaction(SIGHUP, &sa_reload, NULL) < 0) return -1;
    return 0;
}

static int enter_init_mount_ns(void) {
    int fd = open("/proc/1/ns/mnt", O_RDONLY | O_CLOEXEC);
    if (fd < 0) {
        fprintf(stderr, "mxraydns: open /proc/1/ns/mnt: %s\n", strerror(errno));
        return -1;
    }
    if (setns(fd, CLONE_NEWNS) < 0) {
        fprintf(stderr, "mxraydns: setns CLONE_NEWNS: %s\n", strerror(errno));
        close(fd);
        return -1;
    }
    close(fd);
    return 0;
}

static int is_mountpoint(const char *target) {
    FILE *f = fopen("/proc/self/mountinfo", "re");
    if (f == NULL) return 0;

    char line[2048];
    int found = 0;
    while (fgets(line, sizeof(line), f) != NULL) {
        // Columns in /proc/self/mountinfo: id parent major:minor root mount_point ...
        char *p = line;
        char *fields[6];
        int count = 0;
        while (count < 5) {
            char *sp = strchr(p, ' ');
            if (sp == NULL) break;
            *sp = '\0';
            fields[count++] = p;
            p = sp + 1;
        }
        if (count == 5 && strcmp(fields[4], target) == 0) {
            found = 1;
            break;
        }
    }
    fclose(f);
    return found;
}

static void cleanup_mounts(void) {
    for (int i = 0; i < 4 && is_mountpoint(REAL_DNSPROXYD); i++) {
        if (umount2(REAL_DNSPROXYD, MNT_DETACH) < 0) break;
    }
    for (int i = 0; i < 4 && is_mountpoint(LEGACY_SAVED_REAL_DNSPROXYD); i++) {
        if (umount2(LEGACY_SAVED_REAL_DNSPROXYD, MNT_DETACH) < 0) break;
    }
    if (unlink(PROXY_DNSPROXYD) < 0 && errno != ENOENT) {
        fprintf(stderr, "mxraydns: unlink %s: %s\n", PROXY_DNSPROXYD, strerror(errno));
    }
    if (!is_mountpoint(LEGACY_SAVED_REAL_DNSPROXYD)) {
        if (unlink(LEGACY_SAVED_REAL_DNSPROXYD) < 0 && errno != ENOENT) {
            fprintf(stderr, "mxraydns: unlink %s: %s\n", LEGACY_SAVED_REAL_DNSPROXYD, strerror(errno));
        }
    }
}

static int setup_proxy_socket(void) {
    cleanup_mounts();

    struct stat st;
    if (lstat(REAL_DNSPROXYD, &st) < 0 || !S_ISSOCK(st.st_mode)) {
        fprintf(stderr, "mxraydns: %s is not a socket: %s\n", REAL_DNSPROXYD, strerror(errno));
        return -1;
    }
    g_dnsproxyd_gid = st.st_gid;

    char secontext[256];
    memset(secontext, 0, sizeof(secontext));
    ssize_t xlen = lgetxattr(REAL_DNSPROXYD, "security.selinux", secontext, sizeof(secontext) - 1);
    if (xlen <= 0) {
        strncpy(secontext, DEFAULT_SECONTEXT, sizeof(secontext) - 1);
    } else {
        secontext[xlen] = '\0';
    }

    int listen_fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (listen_fd < 0) {
        fprintf(stderr, "mxraydns: socket AF_UNIX: %s\n", strerror(errno));
        cleanup_mounts();
        return -1;
    }

    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    strncpy(addr.sun_path, PROXY_DNSPROXYD, sizeof(addr.sun_path) - 1);

    unlink(PROXY_DNSPROXYD);
    if (bind(listen_fd, (struct sockaddr *) &addr, sizeof(addr)) < 0) {
        fprintf(stderr, "mxraydns: bind %s: %s\n", PROXY_DNSPROXYD, strerror(errno));
        close(listen_fd);
        cleanup_mounts();
        return -1;
    }

    struct stat proxy_st;
    if (lstat(PROXY_DNSPROXYD, &proxy_st) < 0) {
        fprintf(stderr, "mxraydns: lstat %s: %s\n", PROXY_DNSPROXYD, strerror(errno));
        close(listen_fd);
        cleanup_mounts();
        return -1;
    }
    g_proxy_dev = proxy_st.st_dev;
    g_proxy_ino = proxy_st.st_ino;

    if (chown(PROXY_DNSPROXYD, 0, g_dnsproxyd_gid) < 0 || chmod(PROXY_DNSPROXYD, 0660) < 0) {
        fprintf(stderr, "mxraydns: chown/chmod %s: %s\n", PROXY_DNSPROXYD, strerror(errno));
        close(listen_fd);
        cleanup_mounts();
        return -1;
    }

    if (lsetxattr(PROXY_DNSPROXYD, "security.selinux", secontext, strlen(secontext) + 1, 0) < 0) {
        if (errno != ENOTSUP && errno != EOPNOTSUPP) {
            fprintf(stderr, "mxraydns: setxattr %s (%s): %s\n", PROXY_DNSPROXYD, secontext, strerror(errno));
        }
    }

    if (listen(listen_fd, 128) < 0) {
        fprintf(stderr, "mxraydns: listen %s: %s\n", PROXY_DNSPROXYD, strerror(errno));
        close(listen_fd);
        cleanup_mounts();
        return -1;
    }

    return listen_fd;
}

static int detach_worker_mount_ns(void) {
    if (unshare(CLONE_NEWNS) < 0) {
        fprintf(stderr, "mxraydns: worker unshare CLONE_NEWNS: %s\n", strerror(errno));
        return -1;
    }
    if (mount(NULL, "/dev", NULL, MS_REC | MS_PRIVATE, NULL) < 0) {
        if (errno != EINVAL || mount(NULL, "/", NULL, MS_REC | MS_PRIVATE, NULL) < 0) {
            fprintf(stderr, "mxraydns: worker make /dev private: %s\n", strerror(errno));
            return -1;
        }
    }

    struct stat st;
    if (lstat(REAL_DNSPROXYD, &st) < 0 || !S_ISSOCK(st.st_mode)) {
        fprintf(stderr, "mxraydns: worker %s unavailable after detach: %s\n", REAL_DNSPROXYD, strerror(errno));
        return -1;
    }
    if (st.st_dev == g_proxy_dev && st.st_ino == g_proxy_ino) {
        fprintf(stderr, "mxraydns: worker %s unexpectedly resolves to proxy socket\n", REAL_DNSPROXYD);
        return -1;
    }
    return 0;
}

static int mount_proxy_over_real(void) {
    if (mount(PROXY_DNSPROXYD, REAL_DNSPROXYD, NULL, MS_BIND, NULL) < 0) {
        fprintf(stderr, "mxraydns: bind mount %s -> %s: %s\n", PROXY_DNSPROXYD, REAL_DNSPROXYD, strerror(errno));
        return -1;
    }
    return 0;
}

static int cmp_u32(const void *a, const void *b) {
    uint32_t ua = *(const uint32_t *) a;
    uint32_t ub = *(const uint32_t *) b;
    return (ua > ub) - (ua < ub);
}

static void free_policy(policy_t *p) {
    free(p->profiles);
    free(p->bypass_uids);
    free(p->block_uids);
    memset(p, 0, sizeof(*p));
}

static int append_u32(uint32_t **arr, size_t *count, size_t *cap, uint32_t val) {
    if (*count == *cap) {
        size_t next = (*cap == 0) ? 16 : (*cap * 2);
        uint32_t *resized = realloc(*arr, next * sizeof(uint32_t));
        if (resized == NULL) return -1;
        *arr = resized;
        *cap = next;
    }
    (*arr)[(*count)++] = val;
    return 0;
}

static int load_policy_from_file(const char *path) {
    FILE *f = fopen(path, "re");
    if (f == NULL) {
        fprintf(stderr, "mxraydns: open policy %s: %s\n", path, strerror(errno));
        return -1;
    }

    policy_t next;
    memset(&next, 0, sizeof(next));
    size_t prof_cap = 0;
    size_t bypass_cap = 0;
    size_t block_cap = 0;
    char line[256];
    int ok = 1;

    while (fgets(line, sizeof(line), f) != NULL) {
        size_t len = strlen(line);
        while (len > 0 && (line[len - 1] == '\n' || line[len - 1] == '\r')) {
            line[--len] = '\0';
        }
        if (len == 0 || line[0] == '#') continue;
        char *eq = strchr(line, '=');
        if (eq == NULL) continue;
        *eq = '\0';
        const char *key = line;
        const char *val = eq + 1;

        char *end = NULL;
        errno = 0;
        unsigned long parsed = strtoul(val, &end, 10);
        if (*val == '\0' || *end != '\0' || errno != 0) continue;

        if (strcmp(key, "active") == 0) {
            next.active = parsed != 0 ? 1 : 0;
        } else if (strcmp(key, "port") == 0) {
            next.port = (parsed > 0 && parsed <= 65535UL) ? (uint16_t) parsed : 0;
        } else if (strcmp(key, "ipv6") == 0) {
            next.ipv6 = parsed != 0 ? 1 : 0;
        } else if (strcmp(key, "app_uid") == 0) {
            next.app_uid = (uint32_t) parsed;
        } else if (strcmp(key, "other_vpn_netid") == 0) {
            next.other_vpn_netid = (uint32_t) parsed;
        } else if (strcmp(key, "profile") == 0) {
            if (append_u32(&next.profiles, &next.profile_count, &prof_cap, (uint32_t) parsed) < 0) {
                ok = 0;
                break;
            }
        } else if (strcmp(key, "bypass") == 0) {
            if (append_u32(&next.bypass_uids, &next.bypass_count, &bypass_cap, (uint32_t) parsed) < 0) {
                ok = 0;
                break;
            }
        } else if (strcmp(key, "block") == 0) {
            if (append_u32(&next.block_uids, &next.block_count, &block_cap, (uint32_t) parsed) < 0) {
                ok = 0;
                break;
            }
        }
    }
    fclose(f);

    if (!ok) {
        free_policy(&next);
        return -1;
    }

    if (next.profile_count > 1) {
        qsort(next.profiles, next.profile_count, sizeof(uint32_t), cmp_u32);
    }
    if (next.bypass_count > 1) {
        qsort(next.bypass_uids, next.bypass_count, sizeof(uint32_t), cmp_u32);
    }
    if (next.block_count > 1) {
        qsort(next.block_uids, next.block_count, sizeof(uint32_t), cmp_u32);
    }

    pthread_rwlock_wrlock(&g_policy_lock);
    policy_t old = g_policy;
    g_policy = next;
    pthread_rwlock_unlock(&g_policy_lock);
    free_policy(&old);
    return 0;
}

static conn_policy_t snapshot_policy_for_uid(uint32_t uid) {
    conn_policy_t snap = {0};
    pthread_rwlock_rdlock(&g_policy_lock);
    snap.port = g_policy.port;
    snap.ipv6 = g_policy.ipv6;
    snap.other_vpn_netid = g_policy.other_vpn_netid;

    int proxied = 0;
    int blocked = 0;
    if (uid != g_policy.app_uid) {
        uint32_t app_id = uid % PER_USER_RANGE;
        uint32_t profile_id = uid / PER_USER_RANGE;
        if (app_id >= APP_ID_MIN && app_id <= APP_ID_MAX) {
            int in_profile = g_policy.profile_count > 0 &&
                bsearch(&profile_id, g_policy.profiles, g_policy.profile_count, sizeof(uint32_t), cmp_u32) != NULL;
            if (in_profile) {
                blocked = g_policy.block_count > 0 &&
                    bsearch(&uid, g_policy.block_uids, g_policy.block_count, sizeof(uint32_t), cmp_u32) != NULL;
                if (!blocked && g_policy.active) {
                    int bypassed = g_policy.bypass_count > 0 &&
                        bsearch(&uid, g_policy.bypass_uids, g_policy.bypass_count, sizeof(uint32_t), cmp_u32) != NULL;
                    if (!bypassed && g_policy.port > 0) proxied = 1;
                }
            }
        }
    }
    snap.is_proxied = proxied;
    snap.is_blocked = blocked;
    pthread_rwlock_unlock(&g_policy_lock);
    return snap;
}

static int write_all(int fd, const void *buf, size_t len) {
    const uint8_t *p = (const uint8_t *) buf;
    size_t sent = 0;
    while (sent < len) {
        ssize_t n = send(fd, p + sent, len - sent, MSG_NOSIGNAL);
        if (n < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        if (n == 0) return -1;
        sent += (size_t) n;
    }
    return 0;
}

static int send_be32(int fd, uint32_t value) {
    uint32_t be = htonl(value);
    return write_all(fd, &be, sizeof(be));
}

static int send_len_and_data(int fd, uint32_t len, const void *data) {
    if (send_be32(fd, len) < 0) return -1;
    if (len == 0) return 0;
    return write_all(fd, data, len);
}

static int send_code(int fd, int code) {
    char buf[4];
    snprintf(buf, sizeof(buf), "%.3d", code);
    return write_all(fd, buf, sizeof(buf));
}

static int send_binary_msg(int fd, int code, const void *data, uint32_t len) {
    char hdr[8];
    snprintf(hdr, 4, "%.3d", code);
    uint32_t be_len = htonl(len);
    memcpy(hdr + 4, &be_len, sizeof(be_len));
    if (write_all(fd, hdr, sizeof(hdr)) < 0) return -1;
    if (len > 0 && data != NULL) {
        return write_all(fd, data, len);
    }
    return 0;
}

// Opens a connection to real netd while impersonating only this worker thread's effective UID/GID
// via raw Linux syscalls (per-thread, unlike POSIX setresuid), so netd's SO_PEERCRED sees the
// original caller's UID/GID for per-app VPN routing, network restrictions, and Private DNS policy.
static int connect_real_netd_as_peer(const struct ucred *cred, int has_cred, int *out_errno) {
    struct stat real_st;
    if (lstat(REAL_DNSPROXYD, &real_st) < 0) {
        *out_errno = errno;
        return -1;
    }
    if (real_st.st_dev == g_proxy_dev && real_st.st_ino == g_proxy_ino) {
        fprintf(stderr, "mxraydns: refusing self-loop connect to %s\n", REAL_DNSPROXYD);
        *out_errno = ECONNREFUSED;
        return -1;
    }

    int impersonated = 0;
    if (has_cred && (cred->uid != 0 || cred->gid != 0)) {
        gid_t socket_group = g_dnsproxyd_gid;
        if (syscall(MX_SYS_SETGROUPS, (size_t) 1, &socket_group) == 0 &&
            syscall(MX_SYS_SETRESGID, (gid_t) 0, (gid_t) cred->gid, (gid_t) 0) == 0 &&
            syscall(MX_SYS_SETRESUID, (uid_t) 0, (uid_t) cred->uid, (uid_t) 0) == 0) {
            impersonated = 1;
        } else {
            int err = errno;
            (void) syscall(MX_SYS_SETRESUID, (uid_t) 0, (uid_t) 0, (uid_t) 0);
            (void) syscall(MX_SYS_SETRESGID, (gid_t) 0, (gid_t) 0, (gid_t) 0);
            (void) syscall(MX_SYS_SETGROUPS, (size_t) 0, NULL);
            *out_errno = err;
            return -1;
        }
    }

    int real_fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    int saved_err = errno;
    if (real_fd >= 0) {
        struct sockaddr_un addr;
        memset(&addr, 0, sizeof(addr));
        addr.sun_family = AF_UNIX;
        // Worker runs in a private /dev mount namespace where REAL_DNSPROXYD is always real netd.
        strncpy(addr.sun_path, REAL_DNSPROXYD, sizeof(addr.sun_path) - 1);
        if (connect(real_fd, (struct sockaddr *) &addr, sizeof(addr)) < 0) {
            saved_err = errno;
            close(real_fd);
            real_fd = -1;
        } else {
            saved_err = 0;
        }
    }

    if (impersonated) {
        if (syscall(MX_SYS_SETRESUID, (uid_t) 0, (uid_t) 0, (uid_t) 0) != 0 ||
            syscall(MX_SYS_SETRESGID, (gid_t) 0, (gid_t) 0, (gid_t) 0) != 0 ||
            syscall(MX_SYS_SETGROUPS, (size_t) 0, NULL) != 0) {
            fprintf(stderr, "mxraydns: fatal: failed to restore root thread credentials: %s\n", strerror(errno));
            _exit(1);
        }
    }

    *out_errno = saved_err;
    return real_fd;
}

static void splice_to_real_netd(
    int client_fd,
    const struct ucred *cred,
    int has_cred,
    const uint8_t *prefix,
    size_t prefix_len
) {
    int err = 0;
    int real_fd = connect_real_netd_as_peer(cred, has_cred, &err);
    if (real_fd < 0) {
        // If netd died/restarted underneath our bind mount, exit immediately so supervisor restores it.
        if (err == ECONNREFUSED || err == ENOENT) {
            fprintf(stderr, "mxraydns: real netd unavailable (%s); exiting for recovery\n", strerror(err));
            kill(getpid(), SIGTERM);
        }
        return;
    }

    if (prefix_len > 0 && write_all(real_fd, prefix, prefix_len) < 0) {
        close(real_fd);
        return;
    }

    int client_eof = 0;
    int real_eof = 0;
    uint8_t buf[4096];

    while (!client_eof || !real_eof) {
        struct pollfd fds[2];
        int nfds = 0;
        int c_idx = -1;
        int r_idx = -1;
        if (!client_eof) {
            c_idx = nfds;
            fds[nfds].fd = client_fd;
            fds[nfds].events = POLLIN;
            fds[nfds].revents = 0;
            nfds++;
        }
        if (!real_eof) {
            r_idx = nfds;
            fds[nfds].fd = real_fd;
            fds[nfds].events = POLLIN;
            fds[nfds].revents = 0;
            nfds++;
        }
        if (nfds == 0) break;

        int ready = poll(fds, (nfds_t) nfds, SPLICE_IDLE_TIMEOUT_MS);
        if (ready < 0) {
            if (errno == EINTR) continue;
            break;
        }
        if (ready == 0) break;

        if (c_idx >= 0 && (fds[c_idx].revents & (POLLIN | POLLHUP | POLLERR))) {
            ssize_t n = recv(client_fd, buf, sizeof(buf), 0);
            if (n > 0) {
                if (write_all(real_fd, buf, (size_t) n) < 0) break;
            } else {
                client_eof = 1;
                shutdown(real_fd, SHUT_WR);
            }
        }
        if (r_idx >= 0 && (fds[r_idx].revents & (POLLIN | POLLHUP | POLLERR))) {
            ssize_t n = recv(real_fd, buf, sizeof(buf), 0);
            if (n > 0) {
                if (write_all(client_fd, buf, (size_t) n) < 0) break;
            } else {
                real_eof = 1;
                shutdown(client_fd, SHUT_WR);
            }
        }
    }

    close(real_fd);
}

static int is_ip_literal(const char *host) {
    struct in_addr v4;
    struct in6_addr v6;
    if (strchr(host, '%') != NULL) return 1;
    if (inet_pton(AF_INET, host, &v4) == 1) return 1;
    if (inet_pton(AF_INET6, host, &v6) == 1) return 1;
    return 0;
}

static int should_bypass_hostname(const char *host) {
    if (host == NULL || host[0] == '\0' || strcmp(host, "^") == 0) return 1;
    size_t len = strlen(host);
    while (len > 0 && host[len - 1] == '.') len--;
    if (len == 0 || len > 253) return 1;
    // Single-label names (localhost, LAN hosts, MagicDNS short names) need netd search domains / hosts.
    if (memchr(host, '.', len) == NULL) return 1;
    if (is_ip_literal(host)) return 1;
    if (len >= 10 && strncasecmp(host + len - 10, ".localhost", 10) == 0) return 1;
    // Leave RFC 6762 mDNS names with Android's resolver instead of forwarding to unicast DNS.
    if (len >= 6 && strncasecmp(host + len - 6, ".local", 6) == 0) return 1;
    return 0;
}

static int parse_service_port(const char *serv, uint16_t *out_port) {
    if (serv == NULL || strcmp(serv, "^") == 0 || serv[0] == '\0') {
        *out_port = 0;
        return 0;
    }
    char *end = NULL;
    errno = 0;
    unsigned long p = strtoul(serv, &end, 10);
    if (*end == '\0' && errno == 0 && p <= 65535UL) {
        *out_port = (uint16_t) p;
        return 0;
    }
    struct servent *se = getservbyname(serv, NULL);
    if (se != NULL) {
        *out_port = ntohs((uint16_t) se->s_port);
        return 0;
    }
    return -1;
}

static int build_dns_query(const char *host, uint16_t qtype, uint16_t txid, uint8_t *out, size_t out_cap) {
    if (out_cap < 512) return -1;
    size_t host_len = strlen(host);
    while (host_len > 0 && host[host_len - 1] == '.') host_len--;
    if (host_len == 0 || host_len > 253) return -1;

    memset(out, 0, 12);
    out[0] = (uint8_t) (txid >> 8);
    out[1] = (uint8_t) (txid & 0xff);
    out[2] = 0x01; // RD=1
    out[5] = 0x01; // QDCOUNT=1

    size_t pos = 12;
    size_t i = 0;
    while (i < host_len) {
        size_t start = i;
        while (i < host_len && host[i] != '.') i++;
        size_t label_len = i - start;
        if (label_len == 0 || label_len > 63 || pos + 1 + label_len + 5 > out_cap) return -1;
        out[pos++] = (uint8_t) label_len;
        memcpy(out + pos, host + start, label_len);
        pos += label_len;
        if (i < host_len && host[i] == '.') i++;
    }
    out[pos++] = 0x00;
    out[pos++] = (uint8_t) (qtype >> 8);
    out[pos++] = (uint8_t) (qtype & 0xff);
    out[pos++] = (uint8_t) (DNS_CLASS_IN >> 8);
    out[pos++] = (uint8_t) (DNS_CLASS_IN & 0xff);
    return (int) pos;
}

static int skip_dns_name(const uint8_t *pkt, size_t pkt_len, size_t offset, size_t *next_offset) {
    size_t cur = offset;
    int jumped = 0;
    int steps = 0;
    while (cur < pkt_len && steps++ < 128) {
        uint8_t len = pkt[cur];
        if (len == 0) {
            if (!jumped) *next_offset = cur + 1;
            return 0;
        }
        if ((len & 0xc0) == 0xc0) {
            if (cur + 1 >= pkt_len) return -1;
            uint16_t ptr = (uint16_t) (((len & 0x3f) << 8) | pkt[cur + 1]);
            if (ptr >= pkt_len) return -1;
            if (!jumped) {
                *next_offset = cur + 2;
                jumped = 1;
            }
            cur = ptr;
        } else if ((len & 0xc0) == 0) {
            if (cur + 1 + len > pkt_len) return -1;
            cur += 1 + len;
        } else {
            return -1;
        }
    }
    return -1;
}

static int decode_dns_name(const uint8_t *pkt, size_t pkt_len, size_t offset, char *out, size_t out_cap) {
    size_t cur = offset;
    size_t out_pos = 0;
    int steps = 0;
    while (cur < pkt_len && steps++ < 128) {
        uint8_t len = pkt[cur];
        if (len == 0) {
            if (out_pos > 0 && out[out_pos - 1] == '.') out_pos--;
            if (out_pos >= out_cap) return -1;
            out[out_pos] = '\0';
            return 0;
        }
        if ((len & 0xc0) == 0xc0) {
            if (cur + 1 >= pkt_len) return -1;
            uint16_t ptr = (uint16_t) (((len & 0x3f) << 8) | pkt[cur + 1]);
            if (ptr >= pkt_len) return -1;
            cur = ptr;
        } else if ((len & 0xc0) == 0) {
            if (cur + 1 + len > pkt_len) return -1;
            if (out_pos + len + 2 > out_cap) return -1;
            if (out_pos > 0) out[out_pos++] = '.';
            memcpy(out + out_pos, pkt + cur + 1, len);
            out_pos += len;
            cur += 1 + len;
        } else {
            return -1;
        }
    }
    return -1;
}

typedef struct {
    struct in_addr v4[MAX_IPS_PER_FAMILY];
    size_t v4_count;
    struct in6_addr v6[MAX_IPS_PER_FAMILY];
    size_t v6_count;
    char canon[256];
    int saw_timeout;
} dns_result_t;

static void parse_dns_answer(const uint8_t *pkt, size_t pkt_len, uint16_t expected_txid, dns_result_t *res) {
    if (pkt_len < 12) return;
    uint16_t txid = (uint16_t) ((pkt[0] << 8) | pkt[1]);
    if (txid != expected_txid) return;
    if ((pkt[2] & 0x80) == 0) return; // Must be response.

    uint16_t qdcount = (uint16_t) ((pkt[4] << 8) | pkt[5]);
    uint16_t ancount = (uint16_t) ((pkt[6] << 8) | pkt[7]);
    size_t pos = 12;

    for (uint16_t i = 0; i < qdcount; i++) {
        if (skip_dns_name(pkt, pkt_len, pos, &pos) < 0) return;
        if (pos + 4 > pkt_len) return;
        pos += 4;
    }

    for (uint16_t i = 0; i < ancount; i++) {
        if (skip_dns_name(pkt, pkt_len, pos, &pos) < 0) return;
        if (pos + 10 > pkt_len) return;
        uint16_t rtype = (uint16_t) ((pkt[pos] << 8) | pkt[pos + 1]);
        uint16_t rclass = (uint16_t) ((pkt[pos + 2] << 8) | pkt[pos + 3]);
        uint16_t rdlength = (uint16_t) ((pkt[pos + 8] << 8) | pkt[pos + 9]);
        pos += 10;
        if (pos + rdlength > pkt_len) return;

        if (rclass == DNS_CLASS_IN) {
            if (rtype == DNS_TYPE_A && rdlength == 4 && res->v4_count < MAX_IPS_PER_FAMILY) {
                memcpy(&res->v4[res->v4_count++], pkt + pos, 4);
            } else if (rtype == DNS_TYPE_AAAA && rdlength == 16 && res->v6_count < MAX_IPS_PER_FAMILY) {
                memcpy(&res->v6[res->v6_count++], pkt + pos, 16);
            } else if (rtype == DNS_TYPE_CNAME) {
                decode_dns_name(pkt, pkt_len, pos, res->canon, sizeof(res->canon));
            }
        }
        pos += rdlength;
    }
}

static int open_xray_udp_socket(uint16_t port) {
    int fd = socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0);
    if (fd < 0) return -1;
    struct sockaddr_in dst;
    memset(&dst, 0, sizeof(dst));
    dst.sin_family = AF_INET;
    dst.sin_port = htons(port);
    dst.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    if (connect(fd, (struct sockaddr *) &dst, sizeof(dst)) < 0) {
        close(fd);
        return -1;
    }
    return fd;
}

static int64_t monotonic_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t) ts.tv_sec * 1000LL + (int64_t) ts.tv_nsec / 1000000LL;
}

static int exchange_raw_dns_udp(uint16_t port, const uint8_t *query, size_t query_len, uint8_t *ans, size_t ans_cap) {
    int fd = open_xray_udp_socket(port);
    if (fd < 0) return -errno;

    if (send(fd, query, query_len, 0) < 0) {
        int err = errno;
        close(fd);
        return -err;
    }

    int64_t start = monotonic_ms();
    int retried = 0;

    for (;;) {
        int64_t elapsed = monotonic_ms() - start;
        if (elapsed >= DNS_TOTAL_TIMEOUT_MS) {
            close(fd);
            return -ETIMEDOUT;
        }
        int64_t next_deadline = retried ? DNS_TOTAL_TIMEOUT_MS : DNS_RETRY_MS;
        int wait_ms = (int) (next_deadline - elapsed);
        if (wait_ms < 1) wait_ms = 1;

        struct pollfd pfd = {.fd = fd, .events = POLLIN, .revents = 0};
        int ready = poll(&pfd, 1, wait_ms);
        if (ready < 0) {
            if (errno == EINTR) continue;
            int err = errno;
            close(fd);
            return -err;
        }
        if (ready == 0) {
            if (!retried) {
                retried = 1;
                if (send(fd, query, query_len, 0) < 0) {
                    int err = errno;
                    close(fd);
                    return -err;
                }
                continue;
            }
            close(fd);
            return -ETIMEDOUT;
        }
        ssize_t n = recv(fd, ans, ans_cap, 0);
        if (n < 0) {
            if (errno == EAGAIN || errno == EWOULDBLOCK || errno == EINTR) continue;
            int err = errno;
            close(fd);
            return -err;
        }
        close(fd);
        return (int) n;
    }
}

static void query_host_via_xray(uint16_t port, const char *host, int want_v4, int want_v6, dns_result_t *res) {
    memset(res, 0, sizeof(*res));
    int fds[2] = {-1, -1};
    uint8_t queries[2][512];
    int query_lens[2] = {0, 0};
    uint16_t txids[2] = {0, 0};
    int done[2] = {1, 1};
    int retried[2] = {0, 0};

    if (want_v4) {
        txids[0] = (uint16_t) atomic_fetch_add(&g_dns_txid, 1);
        query_lens[0] = build_dns_query(host, DNS_TYPE_A, txids[0], queries[0], sizeof(queries[0]));
        if (query_lens[0] > 0) {
            fds[0] = open_xray_udp_socket(port);
            if (fds[0] >= 0 && send(fds[0], queries[0], (size_t) query_lens[0], 0) > 0) {
                done[0] = 0;
            } else if (fds[0] >= 0) {
                close(fds[0]);
                fds[0] = -1;
            }
        }
    }
    if (want_v6) {
        txids[1] = (uint16_t) atomic_fetch_add(&g_dns_txid, 1);
        query_lens[1] = build_dns_query(host, DNS_TYPE_AAAA, txids[1], queries[1], sizeof(queries[1]));
        if (query_lens[1] > 0) {
            fds[1] = open_xray_udp_socket(port);
            if (fds[1] >= 0 && send(fds[1], queries[1], (size_t) query_lens[1], 0) > 0) {
                done[1] = 0;
            } else if (fds[1] >= 0) {
                close(fds[1]);
                fds[1] = -1;
            }
        }
    }

    int64_t start = monotonic_ms();
    uint8_t reply[MAX_DNS_PACKET];

    while (!done[0] || !done[1]) {
        int64_t elapsed = monotonic_ms() - start;
        if (elapsed >= DNS_TOTAL_TIMEOUT_MS) {
            res->saw_timeout = 1;
            break;
        }

        struct pollfd pfds[2];
        int map[2];
        int nfds = 0;
        int needs_retry = 0;
        for (int i = 0; i < 2; i++) {
            if (!done[i]) {
                pfds[nfds].fd = fds[i];
                pfds[nfds].events = POLLIN;
                pfds[nfds].revents = 0;
                map[nfds] = i;
                nfds++;
                if (!retried[i]) needs_retry = 1;
            }
        }
        int64_t deadline = needs_retry ? DNS_RETRY_MS : DNS_TOTAL_TIMEOUT_MS;
        int wait_ms = (int) (deadline - elapsed);
        if (wait_ms < 1) wait_ms = 1;

        int ready = poll(pfds, (nfds_t) nfds, wait_ms);
        if (ready < 0) {
            if (errno == EINTR) continue;
            break;
        }
        if (ready == 0) {
            if (needs_retry) {
                for (int i = 0; i < 2; i++) {
                    if (!done[i] && !retried[i]) {
                        retried[i] = 1;
                        if (send(fds[i], queries[i], (size_t) query_lens[i], 0) < 0) {
                            done[i] = 1;
                        }
                    }
                }
                continue;
            }
            res->saw_timeout = 1;
            break;
        }

        for (int k = 0; k < nfds; k++) {
            int i = map[k];
            if (pfds[k].revents & (POLLIN | POLLERR | POLLHUP)) {
                ssize_t n = recv(fds[i], reply, sizeof(reply), 0);
                if (n > 0) {
                    parse_dns_answer(reply, (size_t) n, txids[i], res);
                } else if (n < 0) {
                    res->saw_timeout = 1;
                }
                done[i] = 1;
            }
        }
    }

    for (int i = 0; i < 2; i++) {
        if (fds[i] >= 0) close(fds[i]);
    }
}

static int send_addrinfo_entry(
    int client_fd,
    int family,
    int socktype,
    int protocol,
    const void *sa,
    uint32_t salen,
    const char *canonname
) {
    if (send_be32(client_fd, 1) < 0) return -1;
    if (send_be32(client_fd, 0) < 0) return -1; // ai_flags
    if (send_be32(client_fd, (uint32_t) family) < 0) return -1;
    if (send_be32(client_fd, (uint32_t) socktype) < 0) return -1;
    if (send_be32(client_fd, (uint32_t) protocol) < 0) return -1;
    if (send_len_and_data(client_fd, salen, sa) < 0) return -1;
    if (canonname != NULL && canonname[0] != '\0') {
        return send_len_and_data(client_fd, (uint32_t) (strlen(canonname) + 1), canonname);
    }
    return send_len_and_data(client_fd, 0, "");
}

// Returns 1 if handled, 0 if caller should splice to real netd.
static int handle_getaddrinfo(
    int client_fd,
    const conn_policy_t *policy,
    char **tokens,
    int token_count
) {
    if (token_count != 8) return 0;
    const char *host = tokens[1];
    const char *serv = tokens[2];
    int ai_flags = (int) strtol(tokens[3], NULL, 10);
    int ai_family = (int) strtol(tokens[4], NULL, 10);
    int ai_socktype = (int) strtol(tokens[5], NULL, 10);
    int ai_protocol = (int) strtol(tokens[6], NULL, 10);
    uint32_t netid = (uint32_t) strtoul(tokens[7], NULL, 10);

    if (ai_flags & (AI_NUMERICHOST | AI_PASSIVE)) return 0;
    if (ai_family != AF_UNSPEC && ai_family != AF_INET && ai_family != AF_INET6) return 0;
    if (policy->other_vpn_netid != 0 && (netid & 0xffffU) == policy->other_vpn_netid) return 0;
    if (should_bypass_hostname(host)) return 0;

    uint16_t port = 0;
    if (parse_service_port(serv, &port) < 0) return 0;

    int want_v4 = (ai_family == AF_UNSPEC || ai_family == AF_INET);
    int want_v6 = (ai_family == AF_UNSPEC || ai_family == AF_INET6) && policy->ipv6;
    if (!want_v4 && !want_v6) {
        int32_t rv = EAI_NODATA;
        send_binary_msg(client_fd, DNS_PROXY_OPERATION_FAILED, &rv, sizeof(rv));
        return 1;
    }

    dns_result_t res;
    query_host_via_xray(policy->port, host, want_v4, want_v6, &res);

    if (res.v4_count == 0 && res.v6_count == 0) {
        int32_t rv = res.saw_timeout ? EAI_AGAIN : EAI_NODATA;
        send_binary_msg(client_fd, DNS_PROXY_OPERATION_FAILED, &rv, sizeof(rv));
        return 1;
    }

    int socktypes[2];
    int protos[2];
    int combo_count = 0;
    if (ai_socktype <= 0 && ai_protocol <= 0) {
        socktypes[0] = SOCK_DGRAM;
        protos[0] = IPPROTO_UDP;
        socktypes[1] = SOCK_STREAM;
        protos[1] = IPPROTO_TCP;
        combo_count = 2;
    } else if (ai_socktype == SOCK_STREAM || (ai_socktype <= 0 && ai_protocol == IPPROTO_TCP)) {
        socktypes[0] = SOCK_STREAM;
        protos[0] = IPPROTO_TCP;
        combo_count = 1;
    } else if (ai_socktype == SOCK_DGRAM || (ai_socktype <= 0 && ai_protocol == IPPROTO_UDP)) {
        socktypes[0] = SOCK_DGRAM;
        protos[0] = IPPROTO_UDP;
        combo_count = 1;
    } else {
        socktypes[0] = ai_socktype;
        protos[0] = ai_protocol;
        combo_count = 1;
    }

    const char *canon = NULL;
    if (ai_flags & AI_CANONNAME) {
        canon = (res.canon[0] != '\0') ? res.canon : host;
    }

    if (send_code(client_fd, DNS_PROXY_QUERY_RESULT) < 0) return 1;

    int sent_canon = 0;
    for (int c = 0; c < combo_count; c++) {
        for (size_t i = 0; i < res.v6_count; i++) {
            struct sockaddr_in6 sin6;
            memset(&sin6, 0, sizeof(sin6));
            sin6.sin6_family = AF_INET6;
            sin6.sin6_port = htons(port);
            sin6.sin6_addr = res.v6[i];
            if (send_addrinfo_entry(
                    client_fd,
                    AF_INET6,
                    socktypes[c],
                    protos[c],
                    &sin6,
                    sizeof(sin6),
                    sent_canon ? NULL : canon
                ) < 0) {
                return 1;
            }
            sent_canon = 1;
        }
        for (size_t i = 0; i < res.v4_count; i++) {
            struct sockaddr_in sin4;
            memset(&sin4, 0, sizeof(sin4));
            sin4.sin_family = AF_INET;
            sin4.sin_port = htons(port);
            sin4.sin_addr = res.v4[i];
            if (send_addrinfo_entry(
                    client_fd,
                    AF_INET,
                    socktypes[c],
                    protos[c],
                    &sin4,
                    sizeof(sin4),
                    sent_canon ? NULL : canon
                ) < 0) {
                return 1;
            }
            sent_canon = 1;
        }
    }
    send_be32(client_fd, 0);
    return 1;
}

static int b64_val(unsigned char c) {
    if (c >= 'A' && c <= 'Z') return c - 'A';
    if (c >= 'a' && c <= 'z') return c - 'a' + 26;
    if (c >= '0' && c <= '9') return c - '0' + 52;
    if (c == '+') return 62;
    if (c == '/') return 63;
    return -1;
}

static int base64_decode(const char *src, uint8_t *dst, size_t dst_cap) {
    size_t out_len = 0;
    uint32_t acc = 0;
    int bits = 0;
    for (const unsigned char *p = (const unsigned char *) src; *p != '\0'; p++) {
        if (*p == '=') break;
        if (isspace(*p)) continue;
        int v = b64_val(*p);
        if (v < 0) return -1;
        acc = (acc << 6) | (uint32_t) v;
        bits += 6;
        if (bits >= 8) {
            bits -= 8;
            if (out_len >= dst_cap) return -1;
            dst[out_len++] = (uint8_t) ((acc >> bits) & 0xffU);
        }
    }
    return (int) out_len;
}

static int handle_resnsend(
    int client_fd,
    const conn_policy_t *policy,
    char **tokens,
    int token_count
) {
    if (token_count != 4) return 0;
    uint32_t netid = (uint32_t) strtoul(tokens[1], NULL, 10);
    if (policy->other_vpn_netid != 0 && (netid & 0xffffU) == policy->other_vpn_netid) return 0;

    uint8_t query[MAX_DNS_PACKET];
    int query_len = base64_decode(tokens[3], query, sizeof(query));
    if (query_len < 12) {
        send_be32(client_fd, (uint32_t) (-EINVAL));
        return 1;
    }

    // Bypass single-label or .localhost questions to real netd so LAN/MagicDNS short names work.
    char qname[256];
    if (decode_dns_name(query, (size_t) query_len, 12, qname, sizeof(qname)) == 0 &&
        should_bypass_hostname(qname)) {
        return 0;
    }

    uint8_t ans[MAX_DNS_PACKET];
    int ans_len = exchange_raw_dns_udp(policy->port, query, (size_t) query_len, ans, sizeof(ans));
    if (ans_len < 0) {
        send_be32(client_fd, (uint32_t) ans_len);
        return 1;
    }
    if (ans_len < 12) {
        send_be32(client_fd, (uint32_t) (-EIO));
        return 1;
    }

    // Restore original query ID to match AOSP ResNSendHandler.
    ans[0] = query[0];
    ans[1] = query[1];
    uint32_t rcode = (uint32_t) (ans[3] & 0x0fU);
    if (send_be32(client_fd, rcode) < 0) return 1;
    send_len_and_data(client_fd, (uint32_t) ans_len, ans);
    return 1;
}

static int handle_gethostbyname(
    int client_fd,
    const conn_policy_t *policy,
    char **tokens,
    int token_count
) {
    if (token_count != 4) return 0;
    uint32_t netid = (uint32_t) strtoul(tokens[1], NULL, 10);
    const char *host = tokens[2];
    int af = (int) strtol(tokens[3], NULL, 10);

    if (policy->other_vpn_netid != 0 && (netid & 0xffffU) == policy->other_vpn_netid) return 0;
    if (af != AF_INET && af != AF_INET6) return 0;
    if (should_bypass_hostname(host)) return 0;

    if (af == AF_INET6 && !policy->ipv6) {
        send_binary_msg(client_fd, DNS_PROXY_OPERATION_FAILED, NULL, 0);
        return 1;
    }

    dns_result_t res;
    query_host_via_xray(policy->port, host, af == AF_INET, af == AF_INET6, &res);

    size_t count = (af == AF_INET) ? res.v4_count : res.v6_count;
    if (count == 0) {
        send_binary_msg(client_fd, DNS_PROXY_OPERATION_FAILED, NULL, 0);
        return 1;
    }

    const char *h_name = (res.canon[0] != '\0') ? res.canon : host;
    if (send_code(client_fd, DNS_PROXY_QUERY_RESULT) < 0) return 1;
    if (send_len_and_data(client_fd, (uint32_t) (strlen(h_name) + 1), h_name) < 0) return 1;
    if (send_len_and_data(client_fd, 0, "") < 0) return 1; // No aliases.
    if (send_be32(client_fd, (uint32_t) af) < 0) return 1;
    uint32_t addr_len = (af == AF_INET) ? 4 : 16;
    if (send_be32(client_fd, addr_len) < 0) return 1;

    for (size_t i = 0; i < count; i++) {
        uint8_t padded[16];
        memset(padded, 0, sizeof(padded));
        if (af == AF_INET) {
            memcpy(padded, &res.v4[i], 4);
        } else {
            memcpy(padded, &res.v6[i], 16);
        }
        // AOSP sendhostent always transmits 16-byte address slots regardless of address family.
        if (send_len_and_data(client_fd, 16, padded) < 0) return 1;
    }
    send_len_and_data(client_fd, 0, "");
    return 1;
}

static void handle_client(int client_fd) {
    struct ucred cred;
    socklen_t cred_len = sizeof(cred);
    if (getsockopt(client_fd, SOL_SOCKET, SO_PEERCRED, &cred, &cred_len) < 0) {
        // Without caller credentials, never forward as UID 0.
        return;
    }

    conn_policy_t policy = snapshot_policy_for_uid((uint32_t) cred.uid);
    if (policy.is_blocked) {
        return;
    }
    if (!policy.is_proxied) {
        splice_to_real_netd(client_fd, &cred, 1, NULL, 0);
        return;
    }

    struct timeval tv = {.tv_sec = CLIENT_IO_TIMEOUT_SEC, .tv_usec = 0};
    setsockopt(client_fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
    setsockopt(client_fd, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv));

    uint8_t raw[MAX_CMD_LEN];
    size_t total = 0;
    size_t nul_pos = 0;
    int found_nul = 0;

    while (total < sizeof(raw)) {
        ssize_t n = recv(client_fd, raw + total, sizeof(raw) - total, 0);
        if (n < 0) {
            if (errno == EINTR) continue;
            return;
        }
        if (n == 0) return;
        uint8_t *nul = memchr(raw + total, '\0', (size_t) n);
        total += (size_t) n;
        if (nul != NULL) {
            nul_pos = (size_t) (nul - raw);
            found_nul = 1;
            break;
        }
    }

    if (!found_nul) {
        splice_to_real_netd(client_fd, &cred, 1, raw, total);
        return;
    }

    char cmd_copy[MAX_CMD_LEN];
    memcpy(cmd_copy, raw, nul_pos + 1);

    char *tokens[16];
    int token_count = 0;
    char *p = cmd_copy;
    while (*p != '\0' && token_count < 16) {
        while (*p == ' ') p++;
        if (*p == '\0') break;
        tokens[token_count++] = p;
        while (*p != '\0' && *p != ' ') p++;
        if (*p == ' ') *p++ = '\0';
    }

    int handled = 0;
    if (token_count > 0) {
        if (strcmp(tokens[0], "getaddrinfo") == 0) {
            handled = handle_getaddrinfo(client_fd, &policy, tokens, token_count);
        } else if (strcmp(tokens[0], "resnsend") == 0) {
            handled = handle_resnsend(client_fd, &policy, tokens, token_count);
        } else if (strcmp(tokens[0], "gethostbyname") == 0) {
            handled = handle_gethostbyname(client_fd, &policy, tokens, token_count);
        }
    }

    if (!handled) {
        struct timeval zero_tv = {.tv_sec = 0, .tv_usec = 0};
        setsockopt(client_fd, SOL_SOCKET, SO_RCVTIMEO, &zero_tv, sizeof(zero_tv));
        setsockopt(client_fd, SOL_SOCKET, SO_SNDTIMEO, &zero_tv, sizeof(zero_tv));
        splice_to_real_netd(client_fd, &cred, 1, raw, total);
    }
}

static void *worker_thread(void *arg) {
    int client_fd = (int) (intptr_t) arg;
    handle_client(client_fd);
    close(client_fd);
    atomic_fetch_sub(&g_active_workers, 1);
    return NULL;
}

static int run_worker_loop(int listen_fd) {
    if (prctl(PR_SET_PDEATHSIG, SIGTERM, 0, 0, 0) < 0) {
        fprintf(stderr, "mxraydns: PR_SET_PDEATHSIG: %s\n", strerror(errno));
    }
    if (install_signal_handlers() < 0) return 1;

    atomic_store(&g_dns_txid, (unsigned int) (time(NULL) ^ getpid()));

    pthread_attr_t attr;
    pthread_attr_init(&attr);
    pthread_attr_setdetachstate(&attr, PTHREAD_CREATE_DETACHED);
    pthread_attr_setstacksize(&attr, WORKER_STACK_BYTES);

    while (!g_stop) {
        if (g_reload) {
            g_reload = 0;
            load_policy_from_file(g_policy_path);
        }

        struct pollfd pfd = {.fd = listen_fd, .events = POLLIN, .revents = 0};
        int ready = poll(&pfd, 1, 250);
        if (ready < 0) {
            if (errno == EINTR) continue;
            break;
        }
        if (ready == 0) continue;

        int client_fd = accept4(listen_fd, NULL, NULL, SOCK_CLOEXEC);
        if (client_fd < 0) {
            if (errno == EINTR || errno == EAGAIN) continue;
            break;
        }

        if (atomic_fetch_add(&g_active_workers, 1) >= MAX_CONCURRENT_CONNS) {
            atomic_fetch_sub(&g_active_workers, 1);
            close(client_fd);
            continue;
        }

        pthread_t tid;
        if (pthread_create(&tid, &attr, worker_thread, (void *) (intptr_t) client_fd) != 0) {
            atomic_fetch_sub(&g_active_workers, 1);
            close(client_fd);
        }
    }

    pthread_attr_destroy(&attr);
    close(listen_fd);
    free_policy(&g_policy);
    return 0;
}

static void write_ready_marker(const char *path) {
    if (path == NULL || path[0] == '\0') return;
    char tmp_path[PATH_MAX];
    int n = snprintf(tmp_path, sizeof(tmp_path), "%s.tmp", path);
    if (n <= 0 || (size_t) n >= sizeof(tmp_path)) return;
    int fd = open(tmp_path, O_CREAT | O_WRONLY | O_TRUNC | O_CLOEXEC, 0644);
    if (fd < 0) return;
    char pid_buf[32];
    int len = snprintf(pid_buf, sizeof(pid_buf), "%d\n", (int) getpid());
    if (len > 0) {
        ssize_t ignored = write(fd, pid_buf, (size_t) len);
        (void) ignored;
    }
    close(fd);
    if (rename(tmp_path, path) < 0) {
        unlink(tmp_path);
    }
}

int main(int argc, char **argv) {
    if (argc < 2) {
        fprintf(stderr, "usage: %s run <policy_file> <ready_file> | %s cleanup\n", argv[0], argv[0]);
        return 2;
    }

    if (enter_init_mount_ns() < 0) return 1;

    if (strcmp(argv[1], "cleanup") == 0) {
        cleanup_mounts();
        return 0;
    }

    if (strcmp(argv[1], "run") != 0 || argc < 4) {
        fprintf(stderr, "usage: %s run <policy_file> <ready_file> | %s cleanup\n", argv[0], argv[0]);
        return 2;
    }

    g_policy_path = argv[2];
    const char *ready_path = argv[3];

    if (install_signal_handlers() < 0) return 1;
    if (load_policy_from_file(g_policy_path) < 0) return 1;

    int listen_fd = setup_proxy_socket();
    if (listen_fd < 0) return 1;

    int sync_pipe[2];
    if (pipe2(sync_pipe, O_CLOEXEC) < 0) {
        fprintf(stderr, "mxraydns: pipe2: %s\n", strerror(errno));
        close(listen_fd);
        cleanup_mounts();
        return 1;
    }

    pid_t parent_pid = getpid();
    pid_t worker_pid = fork();
    if (worker_pid < 0) {
        fprintf(stderr, "mxraydns: fork: %s\n", strerror(errno));
        close(sync_pipe[0]);
        close(sync_pipe[1]);
        close(listen_fd);
        cleanup_mounts();
        return 1;
    }

    if (worker_pid == 0) {
        close(sync_pipe[0]);
        if (prctl(PR_SET_PDEATHSIG, SIGTERM, 0, 0, 0) < 0) {
            fprintf(stderr, "mxraydns: PR_SET_PDEATHSIG: %s\n", strerror(errno));
        }
        if (getppid() != parent_pid || detach_worker_mount_ns() < 0) {
            close(sync_pipe[1]);
            close(listen_fd);
            _exit(1);
        }
        const char ready_byte = 'R';
        ssize_t written = write(sync_pipe[1], &ready_byte, 1);
        close(sync_pipe[1]);
        if (written != 1) {
            close(listen_fd);
            _exit(1);
        }
        return run_worker_loop(listen_fd);
    }

    // Supervisor parent: holds no socket, mounts proxy in PID 1's mount namespace only after the
    // worker has detached its own private /dev mount namespace, then watches worker until exit.
    close(listen_fd);
    close(sync_pipe[1]);
    free_policy(&g_policy);

    char ack = 0;
    ssize_t ack_len = -1;
    do {
        ack_len = read(sync_pipe[0], &ack, 1);
    } while (ack_len < 0 && errno == EINTR && !g_stop);
    close(sync_pipe[0]);

    if (ack_len != 1 || ack != 'R' || g_stop || mount_proxy_over_real() < 0) {
        kill(worker_pid, SIGKILL);
        waitpid(worker_pid, NULL, 0);
        cleanup_mounts();
        return g_stop ? 0 : 1;
    }

    if (!g_stop) {
        write_ready_marker(ready_path);
    }

    int exit_code = 0;
    for (;;) {
        if (g_reload) {
            g_reload = 0;
            kill(worker_pid, SIGHUP);
        }
        if (g_stop) {
            kill(worker_pid, SIGTERM);
            int reaped = 0;
            for (int i = 0; i < 20; i++) {
                if (waitpid(worker_pid, NULL, WNOHANG) == worker_pid) {
                    reaped = 1;
                    break;
                }
                usleep(50000);
            }
            if (!reaped) {
                kill(worker_pid, SIGKILL);
                waitpid(worker_pid, NULL, 0);
            }
            exit_code = 0;
            break;
        }

        int status = 0;
        pid_t rc = waitpid(worker_pid, &status, 0);
        if (rc == worker_pid) {
            exit_code = 1;
            break;
        }
        if (rc < 0 && errno == EINTR) continue;
        exit_code = 1;
        break;
    }

    cleanup_mounts();
    return exit_code;
}
