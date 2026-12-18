/*
 * Supervisor ptrace untuk binary PHP statis (musl) di Android.
 *
 * Masalah: seccomp aplikasi Android menjawab syscall terlarang
 * dengan SIGSYS (SECCOMP_RET_TRAP), bukan ENOSYS. Binary PHP
 * statis memuat syscall yang tidak ada di allowlist aplikasi
 * (mis. faccessat2 jalur eaccess musl, io_uring Swoole, SysV
 * IPC), sehingga satu panggilan membunuh proses server seketika
 * (exit code 159, terbukti di perangkat 2026-12-18 pada request
 * pertama ke phpMyAdmin pengguna). Handler SIGSYS dari PHP tidak
 * bisa dipakai: ekstensi pcntl hanya aktif di SAPI CLI, bukan
 * cli-server.
 *
 * Supervisor ini menjalankan PHP sebagai anak yang di-ptrace.
 * Setiap SIGSYS dari seccomp ditangkap di sini, syscall yang
 * ditolak dijawab -ENOSYS (persis seperti kernel lama yang tidak
 * mengenal syscall itu), dan eksekusi anak dilanjutkan. Jalur
 * fallback di musl/liburing lalu bekerja sebagaimana mestinya
 * (faccessat2 -> emulasi stat, io_uring -> tidak tersedia).
 * Sinyal lain diteruskan apa adanya. Tanpa tracing per-syscall,
 * jadi overhead-nya hanya pada sinyal.
 *
 * Pemakaian: libphpsupervisor.so <binary-php> [argumen php...]
 * Exit code supervisor = exit code PHP (128+sinyal bila PHP mati
 * karena sinyal), supaya exit watcher di aplikasi tetap akurat.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ptrace.h>
#include <sys/types.h>
#include <sys/uio.h>
#include <sys/wait.h>
#include <unistd.h>

#ifndef NT_PRSTATUS
#define NT_PRSTATUS 1
#endif

#ifdef __aarch64__
/* struct user_pt_regs (layout register untuk
 * PTRACE_GETREGSET/NT_PRSTATUS) dari header bionic. */
#include <asm/ptrace.h>
#endif

static volatile sig_atomic_t main_child = -1;

/* Aplikasi menghentikan supervisor (SIGTERM dari destroy()):
 * teruskan ke PHP agar tidak ada proses yatim memegang port. */
static void forward_termination(int signo) {
    if (main_child > 0) {
        kill((pid_t)main_child, signo);
    }
}

int main(int argc, char **argv) {
    if (argc < 2) {
        fprintf(stderr, "[PocketSamp] supervisor: binary PHP tidak diberikan\n");
        return 127;
    }

    pid_t child = fork();
    if (child < 0) {
        perror("[PocketSamp] supervisor fork");
        return 127;
    }
    if (child == 0) {
        ptrace(PTRACE_TRACEME, 0, NULL, NULL);
        raise(SIGSTOP);
        execv(argv[1], &argv[1]);
        fprintf(stderr, "[PocketSamp] supervisor: gagal exec %s: %s\n",
                argv[1], strerror(errno));
        _exit(127);
    }
    main_child = child;

    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_handler = forward_termination;
    sigaction(SIGTERM, &sa, NULL);
    sigaction(SIGINT, &sa, NULL);
    sigaction(SIGHUP, &sa, NULL);

    int status;
    /* Tunggu SIGSTOP awal sebelum exec. */
    if (waitpid(child, &status, 0) < 0) {
        perror("[PocketSamp] supervisor waitpid awal");
        return 127;
    }
    long options = PTRACE_O_EXITKILL | PTRACE_O_TRACEFORK |
                   PTRACE_O_TRACEVFORK | PTRACE_O_TRACECLONE;
    ptrace(PTRACE_SETOPTIONS, child, NULL, (void *)options);
    ptrace(PTRACE_CONT, child, NULL, NULL);

    long sigsys_count = 0;
    int exit_code = 127;

    for (;;) {
        pid_t pid = waitpid(-1, &status, __WALL);
        if (pid < 0) {
            if (errno == EINTR) continue;
            break; /* tidak ada anak lagi */
        }

        if (WIFEXITED(status) || WIFSIGNALED(status)) {
            if (pid == child) {
                exit_code = WIFEXITED(status)
                                ? WEXITSTATUS(status)
                                : 128 + WTERMSIG(status);
                break;
            }
            continue; /* anak turunan selesai, abaikan */
        }
        if (!WIFSTOPPED(status)) {
            ptrace(PTRACE_CONT, pid, NULL, NULL);
            continue;
        }

        int signo = WSTOPSIG(status);
        int event = (status >> 16) & 0xffff;

        if (signo == SIGSYS) {
            /* Syscall ditolak seccomp: jawab -ENOSYS dan lanjutkan
             * melewati instruksi svc, jangan kirim sinyalnya. */
            sigsys_count++;
#ifdef __aarch64__
            struct user_pt_regs regs;
            struct iovec iov = {&regs, sizeof(regs)};
            if (ptrace(PTRACE_GETREGSET, pid, (void *)NT_PRSTATUS, &iov) == 0) {
                unsigned long long nr = regs.regs[8];
                if (nr == 202) {
                    /* accept(): musl memanggil syscall accept langsung,
                     * tetapi allowlist seccomp Android hanya memuat
                     * accept4 (yang dipakai bionic). Menjawab ENOSYS
                     * membuat server PHP berputar selamanya di
                     * "Failed to accept a client (Function not
                     * implemented)" tanpa pernah menerima koneksi
                     * (terbukti di perangkat 2026-12-18). Tulis ulang
                     * jadi accept4 flags=0 dan biarkan svc yang sama
                     * dieksekusi ulang oleh kernel. */
                    regs.regs[8] = 242; /* accept4 */
                    regs.regs[3] = 0;   /* flags */
                    ptrace(PTRACE_SETREGSET, pid, (void *)NT_PRSTATUS,
                           &iov);
                    if (sigsys_count <= 20) {
                        fprintf(stderr,
                                "[PocketSamp] syscall accept ditulis "
                                "ulang jadi accept4 (ke-%ld)\n",
                                sigsys_count);
                        fflush(stderr);
                    }
                    ptrace(PTRACE_CONT, pid, NULL, NULL);
                    continue;
                }
                errno = 0;
                long insn = ptrace(PTRACE_PEEKTEXT, pid,
                                   (void *)regs.pc, NULL);
                if (errno == 0 && (unsigned int)insn == 0xd4000001u) {
                    regs.pc += 4; /* lewati svc #0 */
                }
                regs.regs[0] = (unsigned long long)-ENOSYS;
                ptrace(PTRACE_SETREGSET, pid, (void *)NT_PRSTATUS, &iov);
                if (sigsys_count <= 20 || sigsys_count % 1000 == 0) {
                    fprintf(stderr,
                            "[PocketSamp] syscall %llu diblokir seccomp "
                            "Android, dijawab ENOSYS (ke-%ld)\n",
                            nr, sigsys_count);
                    fflush(stderr);
                }
            }
#endif
            ptrace(PTRACE_CONT, pid, NULL, NULL);
            continue;
        }

        if (event != 0 || signo == SIGTRAP || signo == SIGSTOP) {
            /* Stop ptrace (fork/clone/exec): lanjutkan tanpa sinyal.
             * SIGSTOP asli dari luar untuk PHP tidak dipakai aplikasi;
             * stop awal anak turunan selalu SIGSTOP. */
            ptrace(PTRACE_CONT, pid, NULL, NULL);
            continue;
        }

        /* Sinyal sungguhan: catat alamat fault + PC untuk diagnosis
         * crash (SIGSEGV pada request pertama, 2026-12-18), lalu
         * teruskan ke proses PHP. */
        if (signo == SIGSEGV || signo == SIGBUS || signo == SIGABRT ||
            signo == SIGILL) {
            siginfo_t info;
            memset(&info, 0, sizeof(info));
            ptrace(PTRACE_GETSIGINFO, pid, NULL, &info);
#ifdef __aarch64__
            struct user_pt_regs regs;
            struct iovec iov = {&regs, sizeof(regs)};
            unsigned long long pc = 0;
            if (ptrace(PTRACE_GETREGSET, pid, (void *)NT_PRSTATUS,
                       &iov) == 0) {
                pc = regs.pc;
            }
            fprintf(stderr,
                    "[PocketSamp] PHP kena sinyal %d code=%d "
                    "fault_addr=%p pc=0x%llx\n",
                    signo, info.si_code, info.si_addr, pc);
#else
            fprintf(stderr,
                    "[PocketSamp] PHP kena sinyal %d code=%d "
                    "fault_addr=%p\n",
                    signo, info.si_code, info.si_addr);
#endif
            fflush(stderr);
        }
        ptrace(PTRACE_CONT, pid, NULL, (void *)(long)signo);
    }

    return exit_code;
}
