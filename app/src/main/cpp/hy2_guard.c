#define _GNU_SOURCE

#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/prctl.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

#ifndef PR_SET_CHILD_SUBREAPER
#define PR_SET_CHILD_SUBREAPER 36
#endif

#define HY2_GUARD_VERSION "hy2-guard/1"
#define DEFAULT_GRACE_MS 150L
#define MAX_GRACE_MS 5000L

static volatile int g_sig_pipe_write_fd = -1;

static void signal_handler(int sig) {
    int saved_errno = errno;
    int fd = g_sig_pipe_write_fd;
    if (fd >= 0) {
        uint8_t byte = (uint8_t)(sig & 0xFF);
        ssize_t ignored = write(fd, &byte, 1);
        (void)ignored;
    }
    errno = saved_errno;
}

static int64_t monotonic_ms(void) {
    struct timespec ts;
    if (clock_gettime(CLOCK_MONOTONIC, &ts) != 0) {
        return 0;
    }
    return (int64_t)ts.tv_sec * 1000LL + (int64_t)(ts.tv_nsec / 1000000LL);
}

static void unlink_config(const char *cfg_path) {
    if (cfg_path != NULL && cfg_path[0] != '\0') {
        (void)unlink(cfg_path);
    }
}

static void signal_child(pid_t child, int sig) {
    if (child <= 0) {
        return;
    }
    pid_t pgid = getpgid(child);
    if (pgid == child) {
        (void)kill(-child, sig);
    }
    (void)kill(child, sig);
}

static int reap_child_blocking(pid_t child, int *status_out) {
    int status = 0;
    while (1) {
        pid_t w = waitpid(child, &status, 0);
        if (w == child) {
            if (status_out != NULL) {
                *status_out = status;
            }
            return 0;
        }
        if (w < 0 && errno == EINTR) {
            continue;
        }
        return -1;
    }
}

static void reap_any_subreaped(void) {
    int status = 0;
    while (waitpid(-1, &status, WNOHANG) > 0) {
        /* Drain any remaining reaped grandchildren. */
    }
}

static void close_extra_fds_in_child(void) {
    DIR *dir = opendir("/proc/self/fd");
    if (dir != NULL) {
        int dfd = dirfd(dir);
        struct dirent *ent;
        while ((ent = readdir(dir)) != NULL) {
            if (ent->d_name[0] < '0' || ent->d_name[0] > '9') {
                continue;
            }
            char *end = NULL;
            long fd = strtol(ent->d_name, &end, 10);
            if (end == NULL || *end != '\0') {
                continue;
            }
            if (fd > STDERR_FILENO && fd != dfd && fd <= 65535) {
                (void)close((int)fd);
            }
        }
        closedir(dir);
        return;
    }
    long max_fd = sysconf(_SC_OPEN_MAX);
    if (max_fd < 0 || max_fd > 4096) {
        max_fd = 1024;
    }
    for (int fd = STDERR_FILENO + 1; fd < (int)max_fd; fd++) {
        (void)close(fd);
    }
}

static int check_stdin_action(int fd, int *want_term) {
    /* Returns: 0 = alive/no-op, 1 = immediate kill (EOF/POLLHUP/POLLERR/'K'). */
    struct pollfd pfd;
    pfd.fd = fd;
    pfd.events = POLLIN | POLLHUP | POLLERR;
    pfd.revents = 0;

    int rc;
    do {
        rc = poll(&pfd, 1, 0);
    } while (rc < 0 && errno == EINTR);

    if (rc < 0) {
        return 1;
    }
    if (rc == 0) {
        return 0;
    }
    if (pfd.revents & POLLIN) {
        char buf[64];
        ssize_t n;
        do {
            n = read(fd, buf, sizeof(buf));
        } while (n < 0 && errno == EINTR);
        if (n <= 0) {
            return 1;
        }
        for (ssize_t i = 0; i < n; i++) {
            if (buf[i] == 'K') {
                return 1;
            }
            if (buf[i] == 'T' && want_term != NULL) {
                *want_term = 1;
            }
        }
    }
    if (pfd.revents & (POLLHUP | POLLERR | POLLNVAL)) {
        return 1;
    }
    return 0;
}

static int exit_code_from_status(int status) {
    if (WIFEXITED(status)) {
        return WEXITSTATUS(status);
    }
    if (WIFSIGNALED(status)) {
        return 128 + WTERMSIG(status);
    }
    return 1;
}

int main(int argc, char **argv) {
    const char *cfg_path = NULL;
    long grace_ms = DEFAULT_GRACE_MS;
    int cmd_index = -1;

    for (int i = 1; i < argc; i++) {
        if (strcmp(argv[i], "--version") == 0) {
            (void)puts(HY2_GUARD_VERSION);
            return 0;
        } else if (strcmp(argv[i], "--config") == 0) {
            if (i + 1 >= argc) {
                return 2;
            }
            cfg_path = argv[++i];
        } else if (strcmp(argv[i], "--grace-ms") == 0) {
            if (i + 1 >= argc) {
                return 2;
            }
            char *end = NULL;
            long parsed = strtol(argv[++i], &end, 10);
            if (end == NULL || *end != '\0' || parsed < 0 || parsed > MAX_GRACE_MS) {
                return 2;
            }
            grace_ms = parsed;
        } else if (strcmp(argv[i], "--") == 0) {
            cmd_index = i + 1;
            break;
        } else {
            return 2;
        }
    }

    if (cmd_index < 0 || cmd_index >= argc || argv[cmd_index][0] == '\0') {
        unlink_config(cfg_path);
        return 2;
    }

    /* Best-effort subreaper so any grandchildren are also reparented to this guard. */
    (void)prctl(PR_SET_CHILD_SUBREAPER, 1, 0, 0, 0);

    /* Never die from SIGPIPE before killing and reaping the child. */
    (void)signal(SIGPIPE, SIG_IGN);

    /* If parent already died (stdin pipe closed) before we even fork, clean up and exit. */
    int pre_term = 0;
    if (check_stdin_action(STDIN_FILENO, &pre_term) != 0 || pre_term) {
        unlink_config(cfg_path);
        return 137;
    }

    int sig_pipe[2] = {-1, -1};
    if (pipe2(sig_pipe, O_CLOEXEC | O_NONBLOCK) != 0) {
        unlink_config(cfg_path);
        return 125;
    }
    g_sig_pipe_write_fd = sig_pipe[1];

    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_handler = signal_handler;
    sigemptyset(&sa.sa_mask);
    sa.sa_flags = SA_RESTART;
    if (sigaction(SIGCHLD, &sa, NULL) != 0 ||
        sigaction(SIGTERM, &sa, NULL) != 0 ||
        sigaction(SIGINT, &sa, NULL) != 0) {
        unlink_config(cfg_path);
        (void)close(sig_pipe[0]);
        (void)close(sig_pipe[1]);
        return 125;
    }

    sigset_t block_set;
    sigset_t prev_set;
    sigemptyset(&block_set);
    sigaddset(&block_set, SIGCHLD);
    sigaddset(&block_set, SIGTERM);
    sigaddset(&block_set, SIGINT);
    if (sigprocmask(SIG_BLOCK, &block_set, &prev_set) != 0) {
        unlink_config(cfg_path);
        (void)close(sig_pipe[0]);
        (void)close(sig_pipe[1]);
        return 125;
    }

    pid_t guard_pid = getpid();
    pid_t child = fork();
    if (child < 0) {
        (void)sigprocmask(SIG_SETMASK, &prev_set, NULL);
        unlink_config(cfg_path);
        (void)close(sig_pipe[0]);
        (void)close(sig_pipe[1]);
        return 125;
    }

    if (child == 0) {
        g_sig_pipe_write_fd = -1;
        /*
         * Bind child lifetime directly to the single-threaded guard process in the kernel
         * before execve, and close the fork->prctl race via getppid() verification.
         */
        if (prctl(PR_SET_PDEATHSIG, SIGKILL, 0, 0, 0) != 0) {
            _exit(126);
        }
        if (getppid() != guard_pid) {
            _exit(127);
        }

        /* Place child in its own process group for atomic group signaling. */
        (void)setpgid(0, 0);

        /* Detach child stdin from the parent-death pipe so only the guard holds fd 0. */
        int devnull = open("/dev/null", O_RDONLY);
        if (devnull >= 0) {
            if (devnull != STDIN_FILENO) {
                (void)dup2(devnull, STDIN_FILENO);
                (void)close(devnull);
            }
        } else {
            (void)close(STDIN_FILENO);
        }

        /* Restore default signal dispositions and original mask before exec. */
        (void)signal(SIGCHLD, SIG_DFL);
        (void)signal(SIGTERM, SIG_DFL);
        (void)signal(SIGINT, SIG_DFL);
        (void)signal(SIGPIPE, SIG_DFL);
        (void)sigprocmask(SIG_SETMASK, &prev_set, NULL);

        close_extra_fds_in_child();

        execv(argv[cmd_index], &argv[cmd_index]);
        _exit(127);
    }

    /* Best-effort mirror of setpgid in parent to close the fork->setpgid race. */
    (void)setpgid(child, child);
    (void)sigprocmask(SIG_SETMASK, &prev_set, NULL);

    int child_exited = 0;
    int child_status = 0;
    int term_sent = 0;
    int kill_sent = 0;
    int64_t kill_deadline_ms = 0;

    while (!child_exited) {
        /* Check child status first in case SIGCHLD arrived right after fork. */
        pid_t w = waitpid(child, &child_status, WNOHANG);
        if (w == child) {
            child_exited = 1;
            break;
        }
        if (w < 0 && errno == ECHILD) {
            child_exited = 1;
            break;
        }

        int timeout_ms = -1;
        if (term_sent && !kill_sent) {
            int64_t now = monotonic_ms();
            if (now >= kill_deadline_ms) {
                kill_sent = 1;
                signal_child(child, SIGKILL);
                unlink_config(cfg_path);
                if (reap_child_blocking(child, &child_status) == 0) {
                    child_exited = 1;
                }
                break;
            }
            int64_t rem = kill_deadline_ms - now;
            timeout_ms = (rem > 60000LL) ? 60000 : (int)rem;
        }

        struct pollfd fds[2];
        fds[0].fd = STDIN_FILENO;
        fds[0].events = POLLIN | POLLHUP | POLLERR;
        fds[0].revents = 0;
        fds[1].fd = sig_pipe[0];
        fds[1].events = POLLIN;
        fds[1].revents = 0;

        int rc = poll(fds, 2, timeout_ms);
        if (rc < 0) {
            if (errno == EINTR) {
                continue;
            }
            kill_sent = 1;
            signal_child(child, SIGKILL);
            unlink_config(cfg_path);
            (void)reap_child_blocking(child, &child_status);
            child_exited = 1;
            break;
        }

        if (fds[1].revents & POLLIN) {
            uint8_t sbuf[64];
            ssize_t n;
            while ((n = read(sig_pipe[0], sbuf, sizeof(sbuf))) > 0) {
                for (ssize_t i = 0; i < n; i++) {
                    int sig = (int)sbuf[i];
                    if ((sig == SIGTERM || sig == SIGINT) && !term_sent) {
                        term_sent = 1;
                        if (grace_ms <= 0) {
                            kill_sent = 1;
                            signal_child(child, SIGKILL);
                            unlink_config(cfg_path);
                        } else {
                            signal_child(child, SIGTERM);
                            kill_deadline_ms = monotonic_ms() + grace_ms;
                        }
                    }
                }
            }
        }

        if (fds[0].revents != 0) {
            int want_term = 0;
            int force_kill = 0;
            if (fds[0].revents & POLLIN) {
                char cbuf[64];
                ssize_t n;
                do {
                    n = read(STDIN_FILENO, cbuf, sizeof(cbuf));
                } while (n < 0 && errno == EINTR);
                if (n <= 0) {
                    force_kill = 1;
                } else {
                    for (ssize_t i = 0; i < n; i++) {
                        if (cbuf[i] == 'K') {
                            force_kill = 1;
                        } else if (cbuf[i] == 'T') {
                            want_term = 1;
                        }
                    }
                }
            }
            if (fds[0].revents & (POLLHUP | POLLERR | POLLNVAL)) {
                force_kill = 1;
            }

            if (force_kill) {
                /*
                 * Parent died (SIGKILL) or closed the control pipe.
                 * Immediately terminate the child process group, delete the temp config file,
                 * and reap the child before exiting.
                 */
                kill_sent = 1;
                signal_child(child, SIGKILL);
                unlink_config(cfg_path);
                if (reap_child_blocking(child, &child_status) == 0) {
                    child_exited = 1;
                }
                break;
            }
            if (want_term && !term_sent) {
                term_sent = 1;
                if (grace_ms <= 0) {
                    kill_sent = 1;
                    signal_child(child, SIGKILL);
                    unlink_config(cfg_path);
                } else {
                    signal_child(child, SIGTERM);
                    kill_deadline_ms = monotonic_ms() + grace_ms;
                }
            }
        }
    }

    unlink_config(cfg_path);
    reap_any_subreaped();

    g_sig_pipe_write_fd = -1;
    (void)close(sig_pipe[0]);
    (void)close(sig_pipe[1]);

    return exit_code_from_status(child_status);
}
