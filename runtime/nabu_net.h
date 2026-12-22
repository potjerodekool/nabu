/* Sockets in the interpreter (Linux, macOS and Windows): the natives under java.net.InetAddress and the NIO channels of
 * the JDK (sun.nio.ch.Net, IOUtil, SocketDispatcher, UnixDispatcher, NativeThread, and on Linux EPoll and EventFD, the selector of the
 * JDK; on macOS KQueue; on Windows WindowsSelectorImpl), so that ServerSocketChannel, SocketChannel and Selector (Tomcat's NioEndpoint)
 * run as bytecode on them. IPv4 only: the JDK then makes IPv4 sockets and addresses. A socket is the int in the `fd` field of a
 * FileDescriptor (on Windows too: the JDK does the same with a SOCKET). Included by nabu_classfile.c after
 * nabu_nio.h (nio_new, nio_call) and nabu_fileio.h (fio_field). The blocking calls give up the global lock where threads run. */
#ifndef _WIN32
#include <sys/socket.h>
#include <sys/ioctl.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <arpa/inet.h>
#include <netdb.h>
#include <poll.h>
#include <signal.h>
#include <unistd.h>
#include <pthread.h>
#ifdef __linux__
#include <sys/epoll.h>
#include <sys/eventfd.h>
#endif
#ifdef __APPLE__
#include <sys/event.h>
#include <sys/time.h>
#endif
#define NET_ERRNO() errno
#define NET_EWOULDBLOCK EWOULDBLOCK
#define NET_EAGAIN EAGAIN
#define NET_EINTR EINTR
#define NET_EINPROGRESS EINPROGRESS
#define NET_ECONNRESET ECONNRESET
#define NET_ENOTCONN ENOTCONN
#define NET_ENOTSOCK ENOTSOCK
#define net_strerror(e) strerror(e)
/* the events of the JDK: the bits of poll(2) on Linux and macOS (POLLIN 1, POLLOUT 4, POLLERR 8, POLLHUP 16, POLLNVAL 32) */
#define NET_J_POLLIN POLLIN
#define NET_J_POLLOUT POLLOUT
#define NET_J_POLLERR POLLERR
#define NET_J_POLLHUP POLLHUP
#define NET_J_POLLNVAL POLLNVAL
#define NET_J_POLLCONN POLLOUT
#else
/* Winsock (winsock2.h and ws2tcpip.h come before windows.h in nabu_classfile.c). The events are the same numbers as on Linux, whatever
 * WSAPoll uses: the JDK asks for them (Net.pollinValue ...) and the natives below translate. */
#define NET_ERRNO() WSAGetLastError()
#define NET_EWOULDBLOCK WSAEWOULDBLOCK
#define NET_EAGAIN WSAEWOULDBLOCK
#define NET_EINTR WSAEINTR
#define NET_EINPROGRESS WSAEINPROGRESS
#define NET_ECONNRESET WSAECONNRESET
#define NET_ENOTCONN WSAENOTCONN
#define NET_ENOTSOCK WSAENOTSOCK
#define NET_J_POLLIN 1
#define NET_J_POLLOUT 4
#define NET_J_POLLERR 8
#define NET_J_POLLHUP 16
#define NET_J_POLLNVAL 32
#define NET_J_POLLCONN 64
static const char *net_strerror(int e) {
    static __thread char text[256];
    DWORD n = FormatMessageA(FORMAT_MESSAGE_FROM_SYSTEM | FORMAT_MESSAGE_IGNORE_INSERTS, NULL, (DWORD)e, 0, text, (DWORD)sizeof text - 1, NULL);
    while (n > 0 && (text[n - 1] == '\r' || text[n - 1] == '\n' || text[n - 1] == ' ' || text[n - 1] == '.')) n--;
    text[n] = 0;
    if (n == 0) snprintf(text, sizeof text, "error %d", e);
    return text;
}
#endif
/* the option values of getsockopt and setsockopt are char pointers in Winsock */
#define net_getsockopt(s, l, o, v, n) getsockopt((s), (l), (o), (char *)(v), (n))
#define net_setsockopt(s, l, o, v, n) setsockopt((s), (l), (o), (const char *)(v), (n))

#define NET_IOS_EOF (-1)
#define NET_IOS_UNAVAILABLE (-2)
#define NET_IOS_INTERRUPTED (-3)

static int net_block_begin(void) {
    if (!nabu_threads_active) return 0;
    nabu_gil_release();
    return 1;
}
static void net_block_end(int released) { if (released) nabu_gil_acquire(); }

static void net_startup(void) {
    static int done = 0;
#ifdef _WIN32
    if (!done) { WSADATA wsa; done = 1; WSAStartup(MAKEWORD(2, 2), &wsa); }
#else
    if (!done) { done = 1; signal(SIGPIPE, SIG_IGN); }
#endif
}
static intptr_t net_i(void **args, int nargs, int i) { return i < nargs ? (intptr_t)args[i] : 0; }
static void net_ret(nabu_interp_frame_t *frame, intptr_t v) { frame->result = (void *)v; frame->has_result = 1; }
static void net_void(nabu_interp_frame_t *frame) { frame->has_result = 0; }
static void net_noop(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; net_void(frame); }
static void net_false(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; net_ret(frame, 0); }
static void net_true(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; net_ret(frame, 1); }

/* the socket (C descriptor) of a FileDescriptor, -1 when closed */
static int net_fd(void *fdo) {
    if (fdo == NULL) return -1;
    return (int)(intptr_t)fio_field(fdo, "java/io/FileDescriptor", "fd");
}
static void net_fail(const char *cls, const char *super_cls, const char *what, int err) {
    char msg[300];
    snprintf(msg, sizeof msg, "%s: %s", net_strerror(err), what);
    nabu_interp_throw_msg(cls, super_cls, msg);
}
static void net_socket_fail(const char *what, int err) { net_fail("java/net/SocketException", "java/io/IOException", what, err); }

/* the IPv4 address of an InetAddress (InetAddress.holder.address), host byte order */
static int net_inet_ipv4(void *inet, uint32_t *out) {
    void *holder = fio_field(inet, "java/net/InetAddress", "holder");
    if (holder == NULL) return 0;
    *out = (uint32_t)(intptr_t)fio_field(holder, "java/net/InetAddress$InetAddressHolder", "address");
    return 1;
}
/* an InetAddress of 4 bytes (network order) */
static void *net_inet_make(const unsigned char *b) {
    void *arr = str_new_array(4, 1);
    memcpy((char *)arr + 8, b, 4);
    void *a[1] = { arr };
    return nio_call("java/net/InetAddress", "getByAddress", "([B)Ljava/net/InetAddress;", a, 1);
}

/* ---- sun.nio.ch.Net ---- */
static void net_Net_socket0(nabu_interp_frame_t *frame, void **args, int nargs) {
    net_startup();
    int stream = (int)net_i(args, nargs, 1), reuse = (int)net_i(args, nargs, 2);
    int s = (int)socket(AF_INET, stream ? SOCK_STREAM : SOCK_DGRAM, 0);
    if (s < 0) { net_socket_fail("Socket creation", NET_ERRNO()); net_ret(frame, -1); return; }
    if (reuse) { int one = 1; net_setsockopt(s, SOL_SOCKET, SO_REUSEADDR, &one, sizeof one); }
    net_ret(frame, s);
}
static void net_Net_bind0(nabu_interp_frame_t *frame, void **args, int nargs) {
    int s = net_fd(args[0]); uint32_t ip = 0;
    struct sockaddr_in sa; memset(&sa, 0, sizeof sa);
    if (nargs < 5 || !net_inet_ipv4(args[3], &ip)) { net_socket_fail("Bind (an address that is no IPv4 address)", 0); net_void(frame); return; }
    sa.sin_family = AF_INET; sa.sin_port = htons((unsigned short)net_i(args, nargs, 4)); sa.sin_addr.s_addr = htonl(ip);
    if (bind(s, (struct sockaddr *)&sa, sizeof sa) != 0) net_fail("java/net/BindException", "java/net/SocketException", "bind", NET_ERRNO());
    net_void(frame);
}
static void net_Net_listen(nabu_interp_frame_t *frame, void **args, int nargs) {
    if (listen(net_fd(args[0]), (int)net_i(args, nargs, 1)) != 0) net_socket_fail("Listen", NET_ERRNO());
    net_void(frame);
}
static void net_Net_connect0(nabu_interp_frame_t *frame, void **args, int nargs) {
    int s = net_fd(args[1]); uint32_t ip = 0;
    struct sockaddr_in sa; memset(&sa, 0, sizeof sa);
    if (nargs < 4 || !net_inet_ipv4(args[2], &ip)) { net_socket_fail("Connect (an address that is no IPv4 address)", 0); net_ret(frame, -1); return; }
    sa.sin_family = AF_INET; sa.sin_port = htons((unsigned short)net_i(args, nargs, 3)); sa.sin_addr.s_addr = htonl(ip);
    int rel = net_block_begin();
    int r = connect(s, (struct sockaddr *)&sa, sizeof sa);
    int err = r != 0 ? NET_ERRNO() : 0;
    net_block_end(rel);
    if (r == 0) { net_ret(frame, 1); return; }
    if (err == NET_EINPROGRESS || err == NET_EWOULDBLOCK) { net_ret(frame, NET_IOS_UNAVAILABLE); return; }
    if (err == NET_EINTR) { net_ret(frame, NET_IOS_INTERRUPTED); return; }
    net_fail("java/net/ConnectException", "java/net/SocketException", "connect", err);
    net_ret(frame, -1);
}
/* Net.accept(FileDescriptor fd, FileDescriptor newfd, InetSocketAddress[] isaa): 1 and isaa[0] set, IOStatus.UNAVAILABLE when no
 * connection waits */
static void net_Net_accept(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    struct sockaddr_storage sa; socklen_t len = sizeof sa;
    int rel = net_block_begin();
    int s = (int)accept(net_fd(args[0]), (struct sockaddr *)&sa, &len);
    int err = s < 0 ? NET_ERRNO() : 0;
    net_block_end(rel);
    if (s < 0) {
        if (err == NET_EWOULDBLOCK || err == NET_EAGAIN) { net_ret(frame, NET_IOS_UNAVAILABLE); return; }
        if (err == NET_EINTR) { net_ret(frame, NET_IOS_INTERRUPTED); return; }
        net_socket_fail("Accept", err); net_ret(frame, -1); return;
    }
    fio_set_field(args[1], "java/io/FileDescriptor", "fd", (void *)(intptr_t)s);
    if (sa.ss_family == AF_INET) {
        const struct sockaddr_in *s4 = (const struct sockaddr_in *)&sa;
        void *addr = net_inet_make((const unsigned char *)&s4->sin_addr);
        void *ia[2] = { addr, (void *)(intptr_t)ntohs(s4->sin_port) };
        void *isa = nio_new("java/net/InetSocketAddress", "(Ljava/net/InetAddress;I)V", ia, 2);
        if (args[2] != NULL) ((void **)((char *)args[2] + 8))[0] = isa;
    }
    net_ret(frame, 1);
}
static void net_Net_shutdown(nabu_interp_frame_t *frame, void **args, int nargs) {
    if (shutdown(net_fd(args[0]), (int)net_i(args, nargs, 1)) != 0 && NET_ERRNO() != NET_ENOTCONN) net_socket_fail("Shutdown", NET_ERRNO());
    net_void(frame);
}
static void net_Net_port(nabu_interp_frame_t *frame, void **args, int remote) {
    struct sockaddr_storage sa; socklen_t len = sizeof sa;
    int r = remote ? getpeername(net_fd(args[0]), (struct sockaddr *)&sa, &len) : getsockname(net_fd(args[0]), (struct sockaddr *)&sa, &len);
    if (r != 0) { net_socket_fail(remote ? "getpeername" : "getsockname", NET_ERRNO()); net_ret(frame, -1); return; }
    net_ret(frame, sa.ss_family == AF_INET6 ? ntohs(((struct sockaddr_in6 *)&sa)->sin6_port) : ntohs(((struct sockaddr_in *)&sa)->sin_port));
}
static void net_Net_localPort(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; net_Net_port(frame, args, 0); }
static void net_Net_remotePort(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; net_Net_port(frame, args, 1); }
static void net_Net_inetAddress(nabu_interp_frame_t *frame, void **args, int remote) {
    struct sockaddr_storage sa; socklen_t len = sizeof sa;
    int r = remote ? getpeername(net_fd(args[0]), (struct sockaddr *)&sa, &len) : getsockname(net_fd(args[0]), (struct sockaddr *)&sa, &len);
    if (r != 0 || sa.ss_family != AF_INET) { net_socket_fail(remote ? "getpeername" : "getsockname", r != 0 ? NET_ERRNO() : 0); net_ret(frame, 0); return; }
    net_ret(frame, (intptr_t)net_inet_make((const unsigned char *)&((struct sockaddr_in *)&sa)->sin_addr));
}
static void net_Net_localInetAddress(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; net_Net_inetAddress(frame, args, 0); }
static void net_Net_remoteInetAddress(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; net_Net_inetAddress(frame, args, 1); }
static void net_Net_getIntOption0(nabu_interp_frame_t *frame, void **args, int nargs) {
    int s = net_fd(args[0]); int level = (int)net_i(args, nargs, 2), option = (int)net_i(args, nargs, 3);
    if (level == SOL_SOCKET && option == SO_LINGER) {
        struct linger lg; socklen_t len = sizeof lg;
        if (net_getsockopt(s, level, option, &lg, &len) != 0) { net_socket_fail("getsockopt", NET_ERRNO()); net_ret(frame, 0); return; }
        net_ret(frame, lg.l_onoff ? lg.l_linger : -1); return;
    }
    int v = 0; socklen_t len = sizeof v;
    if (net_getsockopt(s, level, option, &v, &len) != 0) { net_socket_fail("getsockopt", NET_ERRNO()); net_ret(frame, 0); return; }
    net_ret(frame, v);
}
static void net_Net_setIntOption0(nabu_interp_frame_t *frame, void **args, int nargs) {
    int s = net_fd(args[0]); int level = (int)net_i(args, nargs, 2), option = (int)net_i(args, nargs, 3), arg = (int)net_i(args, nargs, 4), r;
    if (level == SOL_SOCKET && option == SO_LINGER) {
        struct linger lg; lg.l_onoff = arg >= 0; lg.l_linger = arg >= 0 ? arg : 0;
        r = net_setsockopt(s, level, option, &lg, sizeof lg);
    } else {
        r = net_setsockopt(s, level, option, &arg, sizeof arg);
    }
    if (r != 0) net_socket_fail("setsockopt", NET_ERRNO());
    net_void(frame);
}
#ifdef _WIN32
/* WSAPoll with the events of the JDK translated: POLLIN/POLLCONN/POLLOUT to read and write readiness, and back */
static short net_wsa_events(int ev) { return (short)(((ev & NET_J_POLLIN) ? POLLRDNORM : 0) | ((ev & (NET_J_POLLOUT | NET_J_POLLCONN)) ? POLLWRNORM : 0)); }
static int net_java_events(int rev) {
    return ((rev & (POLLRDNORM | POLLRDBAND)) ? NET_J_POLLIN : 0) | ((rev & POLLWRNORM) ? NET_J_POLLOUT : 0) | ((rev & POLLERR) ? NET_J_POLLERR : 0)
         | ((rev & POLLHUP) ? NET_J_POLLHUP : 0) | ((rev & POLLNVAL) ? NET_J_POLLNVAL : 0);
}
static int net_poll1(int fd, int events, int64_t timeout, int *revents) {
    WSAPOLLFD p; p.fd = (SOCKET)fd; p.events = net_wsa_events(events); p.revents = 0;
    int r = WSAPoll(&p, 1, (int)(timeout > 2147483647 ? 2147483647 : timeout));
    *revents = r > 0 ? net_java_events(p.revents) : 0;
    return r;
}
#else
static int net_poll1(int fd, int events, int64_t timeout, int *revents) {
    struct pollfd p; p.fd = fd; p.events = (short)events; p.revents = 0;
    int r = poll(&p, 1, (int)(timeout > 2147483647 ? 2147483647 : timeout));
    *revents = r > 0 ? p.revents : 0;
    return r;
}
#endif
static void net_Net_poll(nabu_interp_frame_t *frame, void **args, int nargs) {
    int64_t timeout = (int64_t)net_i(args, nargs, 2); int revents = 0;
    int rel = net_block_begin();
    int r = net_poll1(net_fd(args[0]), (int)net_i(args, nargs, 1), timeout, &revents);
    int err = r < 0 ? NET_ERRNO() : 0;
    net_block_end(rel);
    if (r < 0) { if (err == NET_EINTR) { net_ret(frame, 0); return; } net_socket_fail("poll", err); net_ret(frame, 0); return; }
    net_ret(frame, r == 0 ? 0 : revents);
}
static void net_Net_pollConnect(nabu_interp_frame_t *frame, void **args, int nargs) {
    int s = net_fd(args[0]); int revents = 0;
    int64_t timeout = (int64_t)net_i(args, nargs, 1);
    int rel = net_block_begin();
    int r = net_poll1(s, NET_J_POLLOUT, timeout, &revents);
    net_block_end(rel);
    if (r <= 0) { net_ret(frame, 0); return; }
    int error = 0; socklen_t len = sizeof error;
    net_getsockopt(s, SOL_SOCKET, SO_ERROR, &error, &len);
    if (error != 0) { net_fail("java/net/ConnectException", "java/net/SocketException", "connect", error); net_ret(frame, 0); return; }
    net_ret(frame, 1);
}
static void net_Net_available(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs; int n = 0;
#ifdef _WIN32
    u_long avail = 0;
    if (ioctlsocket(net_fd(args[0]), FIONREAD, &avail) != 0) { net_socket_fail("available", NET_ERRNO()); net_ret(frame, 0); return; }
    n = (int)avail;
#else
    if (ioctl(net_fd(args[0]), FIONREAD, &n) != 0) { net_socket_fail("available", NET_ERRNO()); net_ret(frame, 0); return; }
#endif
    net_ret(frame, n);
}
static void net_pollin(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; net_ret(frame, NET_J_POLLIN); }
static void net_pollout(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; net_ret(frame, NET_J_POLLOUT); }
static void net_pollerr(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; net_ret(frame, NET_J_POLLERR); }
static void net_pollhup(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; net_ret(frame, NET_J_POLLHUP); }
static void net_pollnval(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; net_ret(frame, NET_J_POLLNVAL); }
static void net_pollconn(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; net_ret(frame, NET_J_POLLCONN); }
static void net_minus1(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; net_ret(frame, -1); }

/* ---- IOUtil ---- */
static void net_IOUtil_fdVal(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; net_ret(frame, net_fd(args[0])); }
static void net_IOUtil_setfdVal(nabu_interp_frame_t *frame, void **args, int nargs) {
    fio_set_field(args[0], "java/io/FileDescriptor", "fd", (void *)(intptr_t)net_i(args, nargs, 1)); net_void(frame);
}
static void net_IOUtil_configureBlocking(nabu_interp_frame_t *frame, void **args, int nargs) {
    int fd = net_fd(args[0]);
    if (fd >= 0) {
#ifdef _WIN32
        u_long nonblocking = net_i(args, nargs, 1) ? 0 : 1;
        ioctlsocket((SOCKET)fd, FIONBIO, &nonblocking);
#else
        int flags = fcntl(fd, F_GETFL, 0);
        if (flags >= 0) fcntl(fd, F_SETFL, net_i(args, nargs, 1) ? (flags & ~O_NONBLOCK) : (flags | O_NONBLOCK));
#endif
    }
    net_void(frame);
}
static void net_IOUtil_fdLimit(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; net_ret(frame, 65536); }
static void net_IOUtil_iovMax(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; net_ret(frame, 16); }
static void net_IOUtil_writevMax(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; net_ret(frame, 0x7fffffff); }
#ifndef _WIN32
static void net_IOUtil_makePipe(nabu_interp_frame_t *frame, void **args, int nargs) {
    int sv[2];
    if (socketpair(AF_UNIX, SOCK_STREAM, 0, sv) != 0) { net_socket_fail("Pipe creation", NET_ERRNO()); net_ret(frame, 0); return; }
    if (!net_i(args, nargs, 0)) {
        for (int i = 0; i < 2; i++) { int f = fcntl(sv[i], F_GETFL, 0); if (f >= 0) fcntl(sv[i], F_SETFL, f | O_NONBLOCK); }
    }
    net_ret(frame, (intptr_t)(((int64_t)sv[0] << 32) | (int64_t)(uint32_t)sv[1]));
}
#endif
static void net_IOUtil_write1(nabu_interp_frame_t *frame, void **args, int nargs) {
    char b = (char)net_i(args, nargs, 1);
    int n = (int)send((int)net_i(args, nargs, 0), &b, 1, 0);
    if (n < 0) {
        if (NET_ERRNO() == NET_EWOULDBLOCK) { net_ret(frame, NET_IOS_UNAVAILABLE); return; }
        if (NET_ERRNO() == NET_EINTR) { net_ret(frame, NET_IOS_INTERRUPTED); return; }
        net_socket_fail("write", NET_ERRNO());
    }
    net_ret(frame, n);
}
/* a socket, an eventfd or a pipe: recv fails on the last two with NET_ENOTSOCK */
static int net_drain_read(int fd, char *buffer, int length) {
    int n = (int)recv(fd, buffer, (size_t)length, 0);
#ifndef _WIN32
    if (n < 0 && NET_ERRNO() == NET_ENOTSOCK) n = (int)read(fd, buffer, (size_t)length);
#endif
    return n;
}
static void net_IOUtil_drain(nabu_interp_frame_t *frame, void **args, int nargs) {
    char buffer[128]; int any = 0, fd = (int)net_i(args, nargs, 0);
    for (;;) { int n = net_drain_read(fd, buffer, sizeof buffer); if (n <= 0) break; any = 1; if (n < (int)sizeof buffer) break; }
    net_ret(frame, any);
}
static void net_IOUtil_drain1(nabu_interp_frame_t *frame, void **args, int nargs) {
    char b[8]; net_ret(frame, net_drain_read((int)net_i(args, nargs, 0), b, 1) > 0 ? 1 : 0);
}

/* ---- SocketDispatcher ---- */
static int32_t net_read_status(int64_t n, int err, int32_t length) {
    if (n > 0 || length == 0) return (int32_t)n;
    if (n == 0) return NET_IOS_EOF;
    if (err == NET_EWOULDBLOCK) return NET_IOS_UNAVAILABLE;
    if (err == NET_EINTR) return NET_IOS_INTERRUPTED;
    net_socket_fail(err == NET_ECONNRESET ? "Connection reset" : "read", err);
    return 0;
}
static void net_SD_read0(nabu_interp_frame_t *frame, void **args, int nargs) {
    int s = net_fd(args[0]); int32_t length = (int32_t)net_i(args, nargs, 2);
    int rel = net_block_begin();
    ssize_t n = recv(s, (void *)(intptr_t)net_i(args, nargs, 1), (size_t)length, 0);
    int err = n < 0 ? NET_ERRNO() : 0;
    net_block_end(rel);
    net_ret(frame, net_read_status(n, err, length));
}
static void net_SD_write0(nabu_interp_frame_t *frame, void **args, int nargs) {
    int s = net_fd(args[0]);
    int rel = net_block_begin();
    ssize_t n = send(s, (const void *)(intptr_t)net_i(args, nargs, 1), (size_t)(int32_t)net_i(args, nargs, 2), 0);
    int err = n < 0 ? NET_ERRNO() : 0;
    net_block_end(rel);
    if (n >= 0) { net_ret(frame, (intptr_t)n); return; }
    if (err == NET_EWOULDBLOCK) { net_ret(frame, NET_IOS_UNAVAILABLE); return; }
    if (err == NET_EINTR) { net_ret(frame, NET_IOS_INTERRUPTED); return; }
    net_socket_fail("write", err); net_ret(frame, 0);
}
typedef struct { void *base; size_t length; } net_iovec;
static void net_SD_readv0(nabu_interp_frame_t *frame, void **args, int nargs) {
    const net_iovec *iov = (const net_iovec *)(intptr_t)net_i(args, nargs, 1); int s = net_fd(args[0]); int32_t count = (int32_t)net_i(args, nargs, 2);
    int64_t total = 0;
    for (int32_t i = 0; i < count; i++) {
        if (iov[i].length == 0) continue;
        int rel = net_block_begin();
        ssize_t n = recv(s, iov[i].base, iov[i].length, 0);
        int err = n < 0 ? NET_ERRNO() : 0;
        net_block_end(rel);
        if (n <= 0) { if (total > 0) break; net_ret(frame, net_read_status(n, err, 1)); return; }
        total += n;
        if ((size_t)n < iov[i].length) break;
    }
    net_ret(frame, (intptr_t)total);
}
static void net_SD_writev0(nabu_interp_frame_t *frame, void **args, int nargs) {
    const net_iovec *iov = (const net_iovec *)(intptr_t)net_i(args, nargs, 1); int s = net_fd(args[0]); int32_t count = (int32_t)net_i(args, nargs, 2);
    int64_t total = 0;
    for (int32_t i = 0; i < count; i++) {
        if (iov[i].length == 0) continue;
        int rel = net_block_begin();
        ssize_t n = send(s, iov[i].base, iov[i].length, 0);
        int err = n < 0 ? NET_ERRNO() : 0;
        net_block_end(rel);
        if (n < 0) {
            if (total > 0) break;
            if (err == NET_EWOULDBLOCK) { net_ret(frame, NET_IOS_UNAVAILABLE); return; }
            if (err == NET_EINTR) { net_ret(frame, NET_IOS_INTERRUPTED); return; }
            net_socket_fail("write", err); net_ret(frame, 0); return;
        }
        total += n;
        if ((size_t)n < iov[i].length) break;
    }
    net_ret(frame, (intptr_t)total);
}
#ifndef _WIN32
/* UnixDispatcher: preClose dup2s a closed socket over the descriptor so that a thread blocked in accept or read on it returns */
static int net_preclose_fd = -1;
static void net_UD_init(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)args; (void)nargs; int sp[2];
    if (net_preclose_fd < 0 && socketpair(AF_UNIX, SOCK_STREAM, 0, sp) == 0) { net_preclose_fd = sp[0]; close(sp[1]); }
    net_void(frame);
}
static void net_UD_close0(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs; int fd = net_fd(args[0]);
    if (fd > 2) close(fd);
    net_void(frame);
}
static void net_UD_preClose0(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs; int fd = net_fd(args[0]);
    if (fd > 2 && net_preclose_fd >= 0) dup2(net_preclose_fd, fd);
    net_void(frame);
}
static void net_closeIntFD(nabu_interp_frame_t *frame, void **args, int nargs) {
    int fd = (int)net_i(args, nargs, 0); (void)args;
    if (fd > 2) close(fd);
    net_void(frame);
}

/* ---- NativeThread: a thread blocked in a channel call is woken by a signal that does nothing (NET_EINTR) ---- */
static int net_interrupt_signal = 0;
static void net_interrupt_handler(int sig) { (void)sig; }
static void net_NT_init(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)args; (void)nargs;
#ifdef SIGRTMAX
    net_interrupt_signal = SIGRTMAX - 2;
#else
    net_interrupt_signal = SIGUSR2;
#endif
    struct sigaction sa; memset(&sa, 0, sizeof sa);
    sa.sa_handler = net_interrupt_handler; sigemptyset(&sa.sa_mask);
    sigaction(net_interrupt_signal, &sa, NULL);
    net_void(frame);
}
static void net_NT_current0(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; net_ret(frame, (intptr_t)pthread_self()); }
static void net_NT_signal0(nabu_interp_frame_t *frame, void **args, int nargs) {
    int64_t t = (int64_t)net_i(args, nargs, 0);
    if (t != 0 && t != -1 && net_interrupt_signal != 0) pthread_kill((pthread_t)(intptr_t)t, net_interrupt_signal);
    net_void(frame);
}

#endif

/* ---- Windows: SocketDispatcher.close0 and the selector of the JDK (WindowsSelectorImpl: select over the sockets of a poll array) ---- */
#ifdef _WIN32
static void net_SD_close0(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs; int fd = (int)(intptr_t)args[0];
    if (fd > 2) closesocket((SOCKET)fd);
    net_void(frame);
}
/* The wakeup socket of the selector: a byte on the sink makes the source readable, a read of it makes it quiet again. */
static void net_WSI_setWakeupSocket0(nabu_interp_frame_t *frame, void **args, int nargs) {
    char b = 1; send((SOCKET)(int)net_i(args, nargs, 1), &b, 1, 0); net_void(frame);
}
static void net_WSI_resetWakeupSocket0(nabu_interp_frame_t *frame, void **args, int nargs) {
    char buffer[128]; int fd = (int)net_i(args, nargs, 1);
    for (;;) { int n = (int)recv((SOCKET)fd, buffer, sizeof buffer, 0); if (n <= 0 || n < (int)sizeof buffer) break; }   /* a socket that is not blocking */
    net_void(frame);
}
/* SubSelector.poll0(long pollAddress, int numfds, int[] readFds, int[] writeFds, int[] exceptFds, long timeout, long fdsBuffer): the
 * poll array is {int fd; short events} of 8 bytes; the three int arrays get the number of ready sockets and then the sockets. timeout is
 * -1 for no end and 0 for none. */
static void net_WSI_poll0(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    const unsigned char *pa = (const unsigned char *)(intptr_t)net_i(args, nargs, 1);
    int n = (int)net_i(args, nargs, 2); int64_t timeout = (int64_t)net_i(args, nargs, 6);
    int *out[3] = { (int *)((char *)args[3] + 8), (int *)((char *)args[4] + 8), (int *)((char *)args[5] + 8) };
    int count[3] = { 0, 0, 0 };
    if (n > 1024) n = 1024;
    WSAPOLLFD fds[1024]; int idx = 0;
    for (int i = 0; i < n; i++) {
        int fd; short ev; memcpy(&fd, pa + 8 * i, 4); memcpy(&ev, pa + 8 * i + 4, 2);
        short we = net_wsa_events(ev);
        if (we == 0) continue;
        fds[idx].fd = (SOCKET)fd; fds[idx].events = we; fds[idx].revents = 0; idx++;
    }
    int rel = net_block_begin(), r;
    if (idx == 0) { if (timeout != 0) Sleep(timeout < 0 ? 100 : (DWORD)(timeout > 100 ? 100 : timeout)); r = 0; }
    else r = WSAPoll(fds, (ULONG)idx, timeout < 0 ? -1 : (int)(timeout > 2147483647 ? 2147483647 : timeout));
    int err = r < 0 ? NET_ERRNO() : 0;
    net_block_end(rel);
    if (r < 0) {
        nabu_interp_throw_msg("java/io/IOException", "java/lang/Exception", net_strerror(err));
        net_ret(frame, 0); return;
    }
    for (int i = 0; i < idx; i++) {
        short rev = fds[i].revents;
        if (rev & (POLLRDNORM | POLLRDBAND | POLLHUP)) out[0][1 + count[0]++] = (int)fds[i].fd;   /* a closed socket is readable: the read ends it */
        if (rev & POLLWRNORM) out[1][1 + count[1]++] = (int)fds[i].fd;
        if (rev & (POLLERR | POLLNVAL)) out[2][1 + count[2]++] = (int)fds[i].fd;
    }
    out[0][0] = count[0]; out[1][0] = count[1]; out[2][0] = count[2];
    net_ret(frame, 0);
}

/* WEPoll, the epoll of the JDK on Windows (the selector of Windows since Java 11, and the poller of virtual threads): the sockets that
 * are registered, with the events asked, and a wait that is a WSAPoll over them. A registration with EPOLLONESHOT is switched off when it
 * has been reported, until a MOD turns it on again. The event is {uint32 events; uint64 socket at 8} of 16 bytes. The calls on one handle
 * are those of one selector, one thread at a time (the wakeup is a byte on a socket of the set). */
typedef struct { SOCKET s; int events; } net_wep_entry;
typedef struct { net_wep_entry *e; int n, cap; } net_wep;
static void net_WEPoll_eventSize(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; net_ret(frame, 16); }
static void net_WEPoll_eventsOffset(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; net_ret(frame, 0); }
static void net_WEPoll_dataOffset(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; net_ret(frame, 8); }
static void net_WEPoll_create(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)args; (void)nargs; net_startup();
    net_wep *w = (net_wep *)calloc(1, sizeof *w);
    net_ret(frame, (intptr_t)w);
}
static void net_WEPoll_close(nabu_interp_frame_t *frame, void **args, int nargs) {
    net_wep *w = (net_wep *)(intptr_t)net_i(args, nargs, 0);
    if (w != NULL) { free(w->e); free(w); }
    net_void(frame);
}
#define NET_EPOLLIN 1
#define NET_EPOLLPRI 2
#define NET_EPOLLOUT 4
#define NET_EPOLLERR 8
#define NET_EPOLLHUP 16
#define NET_EPOLLONESHOT ((int)0x80000000)
static void net_WEPoll_ctl(nabu_interp_frame_t *frame, void **args, int nargs) {   /* (long h, int opcode, long s, int events): 0 or an error number */
    net_wep *w = (net_wep *)(intptr_t)net_i(args, nargs, 0); int op = (int)net_i(args, nargs, 1);
    SOCKET sock = (SOCKET)net_i(args, nargs, 2); int events = (int)net_i(args, nargs, 3), at = -1;
    for (int i = 0; i < w->n; i++) if (w->e[i].s == sock) { at = i; break; }
    if (op == 1) {
        if (at >= 0) { net_ret(frame, 17); return; }   /* EEXIST */
        if (w->n == w->cap) { w->cap = w->cap ? w->cap * 2 : 16; w->e = (net_wep_entry *)realloc(w->e, (size_t)w->cap * sizeof *w->e); }
        w->e[w->n].s = sock; w->e[w->n].events = events; w->n++;
    } else if (at < 0) { net_ret(frame, 2); return; }   /* ENOENT */
    else if (op == 2) w->e[at].events = events;
    else { w->e[at] = w->e[--w->n]; }
    net_ret(frame, 0);
}
static void net_WEPoll_wait(nabu_interp_frame_t *frame, void **args, int nargs) {   /* (long h, long pollAddress, int numfds, int timeout): the number of events */
    net_wep *w = (net_wep *)(intptr_t)net_i(args, nargs, 0); unsigned char *out = (unsigned char *)(intptr_t)net_i(args, nargs, 1);
    int max = (int)net_i(args, nargs, 2), timeout = (int)net_i(args, nargs, 3);
    WSAPOLLFD *fds = (WSAPOLLFD *)malloc((size_t)(w->n > 0 ? w->n : 1) * sizeof *fds); int *at = (int *)malloc((size_t)(w->n > 0 ? w->n : 1) * sizeof *at); int idx = 0;
    for (int i = 0; i < w->n; i++) {
        int ev = w->e[i].events; short we = (short)(((ev & NET_EPOLLIN) ? POLLRDNORM : 0) | ((ev & NET_EPOLLOUT) ? POLLWRNORM : 0));
        if (we == 0 && (ev & (NET_EPOLLONESHOT | 0x7fffffff)) == 0) continue;   /* nothing asked (a oneshot that has been reported) */
        if (we == 0) continue;
        fds[idx].fd = w->e[i].s; fds[idx].events = we; fds[idx].revents = 0; at[idx++] = i;
    }
    int rel = net_block_begin(), r;
    if (idx == 0) { if (timeout != 0) Sleep(timeout < 0 || timeout > 50 ? 50 : (DWORD)timeout); r = 0; }
    else r = WSAPoll(fds, (ULONG)idx, timeout);
    int err = r < 0 ? NET_ERRNO() : 0;
    net_block_end(rel);
    int count = 0;
    if (r < 0) { free(fds); free(at); nabu_interp_throw_msg("java/io/IOException", "java/lang/Exception", net_strerror(err)); net_ret(frame, 0); return; }
    for (int i = 0; i < idx && count < max; i++) {
        short rev = fds[i].revents; int ev = 0;
        if (rev == 0) continue;
        if (rev & (POLLRDNORM | POLLRDBAND)) ev |= NET_EPOLLIN;
        if (rev & POLLWRNORM) ev |= NET_EPOLLOUT;
        if (rev & (POLLERR | POLLNVAL)) ev |= NET_EPOLLERR;
        if (rev & POLLHUP) ev |= NET_EPOLLHUP;
        unsigned char *e = out + 16 * count++;
        memset(e, 0, 16); memcpy(e, &ev, 4); { int64_t sk = (int64_t)fds[i].fd; memcpy(e + 8, &sk, 8); }
        if (w->e[at[i]].events & NET_EPOLLONESHOT) w->e[at[i]].events = NET_EPOLLONESHOT;   /* off until a MOD */
    }
    free(fds); free(at);
    net_ret(frame, count);
}
#endif

/* ---- KQueue (macOS): the selector of the JDK ---- */
#ifdef __APPLE__
static void net_KQueue_keventSize(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; net_ret(frame, (intptr_t)sizeof(struct kevent)); }
static void net_KQueue_identOffset(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; net_ret(frame, (intptr_t)offsetof(struct kevent, ident)); }
static void net_KQueue_filterOffset(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; net_ret(frame, (intptr_t)offsetof(struct kevent, filter)); }
static void net_KQueue_flagsOffset(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; net_ret(frame, (intptr_t)offsetof(struct kevent, flags)); }
static void net_KQueue_create(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)args; (void)nargs; int fd = kqueue();
    if (fd < 0) { nabu_interp_throw_msg("java/io/IOException", "java/lang/Exception", strerror(NET_ERRNO())); net_ret(frame, -1); return; }
    net_ret(frame, fd);
}
/* register(kqfd, fd, filter, flags): 0, or the NET_ERRNO() */
static void net_KQueue_register(nabu_interp_frame_t *frame, void **args, int nargs) {
    struct kevent ev; EV_SET(&ev, (uintptr_t)net_i(args, nargs, 1), (int16_t)net_i(args, nargs, 2), (uint16_t)net_i(args, nargs, 3), 0, 0, NULL);
    int r = kevent((int)net_i(args, nargs, 0), &ev, 1, NULL, 0, NULL);
    net_ret(frame, r < 0 ? NET_ERRNO() : 0);
}
static void net_KQueue_poll(nabu_interp_frame_t *frame, void **args, int nargs) {
    int64_t timeout = net_i(args, nargs, 3); struct timespec ts; struct timespec *tp = NULL;
    if (timeout >= 0) { ts.tv_sec = (time_t)(timeout / 1000); ts.tv_nsec = (long)((timeout % 1000) * 1000000L); tp = &ts; }
    int rel = net_block_begin();
    int r = kevent((int)net_i(args, nargs, 0), NULL, 0, (struct kevent *)(intptr_t)net_i(args, nargs, 1), (int)net_i(args, nargs, 2), tp);
    int err = r < 0 ? NET_ERRNO() : 0;
    net_block_end(rel);
    if (r < 0) {
        if (err == NET_EINTR) { net_ret(frame, 0); return; }
        nabu_interp_throw_msg("java/io/IOException", "java/lang/Exception", net_strerror(err)); net_ret(frame, -1); return;
    }
    net_ret(frame, r);
}
#endif

/* ---- EPoll and EventFD (Linux) ---- */
#ifdef __linux__
static void net_EPoll_eventSize(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; net_ret(frame, (intptr_t)sizeof(struct epoll_event)); }
static void net_EPoll_eventsOffset(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; net_ret(frame, (intptr_t)offsetof(struct epoll_event, events)); }
static void net_EPoll_dataOffset(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; net_ret(frame, (intptr_t)offsetof(struct epoll_event, data)); }
static void net_EPoll_create(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)args; (void)nargs; int fd = epoll_create1(EPOLL_CLOEXEC);
    if (fd < 0) { nabu_interp_throw_msg("java/io/IOException", "java/lang/Exception", strerror(NET_ERRNO())); net_ret(frame, -1); return; }
    net_ret(frame, fd);
}
/* 0, or the NET_ERRNO() */
static void net_EPoll_ctl(nabu_interp_frame_t *frame, void **args, int nargs) {
    struct epoll_event ev; memset(&ev, 0, sizeof ev);
    int fd = (int)net_i(args, nargs, 2); ev.events = (uint32_t)net_i(args, nargs, 3); ev.data.fd = fd;
    net_ret(frame, epoll_ctl((int)net_i(args, nargs, 0), (int)net_i(args, nargs, 1), fd, &ev) == 0 ? 0 : NET_ERRNO());
}
static void net_EPoll_wait(nabu_interp_frame_t *frame, void **args, int nargs) {
    int rel = net_block_begin();
    int r = epoll_wait((int)net_i(args, nargs, 0), (struct epoll_event *)(intptr_t)net_i(args, nargs, 1), (int)net_i(args, nargs, 2), (int)net_i(args, nargs, 3));
    int err = r < 0 ? NET_ERRNO() : 0;
    net_block_end(rel);
    if (r < 0) {
        if (err == NET_EINTR) { net_ret(frame, NET_IOS_INTERRUPTED); return; }
        nabu_interp_throw_msg("java/io/IOException", "java/lang/Exception", net_strerror(err)); net_ret(frame, -1); return;
    }
    net_ret(frame, r);
}
static void net_EventFD_eventfd0(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)args; (void)nargs; int fd = eventfd(0, EFD_CLOEXEC | EFD_NONBLOCK);
    if (fd < 0) { nabu_interp_throw_msg("java/io/IOException", "java/lang/Exception", strerror(NET_ERRNO())); net_ret(frame, -1); return; }
    net_ret(frame, fd);
}
static void net_EventFD_set0(nabu_interp_frame_t *frame, void **args, int nargs) {
    uint64_t one = 1; ssize_t n = write((int)net_i(args, nargs, 0), &one, sizeof one);
    if (n < 0 && NET_ERRNO() != NET_EAGAIN) { nabu_interp_throw_msg("java/io/IOException", "java/lang/Exception", strerror(NET_ERRNO())); net_ret(frame, -1); return; }
    net_ret(frame, 0);
}
#endif

/* ---- java.net.InetAddress: IPv4 names ---- */
static void net_Inet4Impl_getLocalHostName(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)args; (void)nargs; char name[256];
    if (gethostname(name, sizeof name) != 0 || name[0] == 0) snprintf(name, sizeof name, "localhost");
    net_ret(frame, (intptr_t)strdup(name));
}
static void net_Inet4Impl_getHostByAddr(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)args; (void)nargs;
    nabu_interp_throw_msg("java/net/UnknownHostException", "java/io/IOException", "no host name for the address"); net_ret(frame, 0);
}
static void net_Inet4Impl_lookupAllHostAddr(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs; net_startup();
    const char *host = (const char *)args[1];
    struct addrinfo hints, *res = NULL; memset(&hints, 0, sizeof hints);
    hints.ai_family = AF_INET; hints.ai_socktype = SOCK_STREAM;
    if (host == NULL || getaddrinfo(host, NULL, &hints, &res) != 0 || res == NULL) {
        nabu_interp_throw_msg("java/net/UnknownHostException", "java/io/IOException", host != NULL ? host : "null"); net_ret(frame, 0); return;
    }
    int n = 0; for (struct addrinfo *a = res; a != NULL; a = a->ai_next) if (a->ai_family == AF_INET) n++;
    void *arr = new_object_array(n); nabu_interp_tag_array(arr, "[Ljava/net/InetAddress;");
    int i = 0;
    for (struct addrinfo *a = res; a != NULL && i < n; a = a->ai_next) {
        if (a->ai_family != AF_INET) continue;
        void *b = str_new_array(4, 1); memcpy((char *)b + 8, &((struct sockaddr_in *)a->ai_addr)->sin_addr, 4);
        void *ga[2] = { (void *)host, b };
        ((void **)((char *)arr + 8))[i++] = nio_call("java/net/InetAddress", "getByAddress", "(Ljava/lang/String;[B)Ljava/net/InetAddress;", ga, 2);
    }
    freeaddrinfo(res);
    net_ret(frame, (intptr_t)arr);
}

static void register_net_natives(void) {
    const char *N = "sun/nio/ch/Net", *IO = "sun/nio/ch/IOUtil", *SD = "sun/nio/ch/SocketDispatcher", *UD = "sun/nio/ch/UnixDispatcher", *NT = "sun/nio/ch/NativeThread";
    const char *FD = "Ljava/io/FileDescriptor;";
    char d[160];
    register_native(N, "initIDs", "()V", net_noop);
    register_native(N, "isIPv6Available0", "()Z", net_false);
    register_native(N, "isReusePortAvailable0", "()Z", net_false);
    register_native(N, "isExclusiveBindAvailable", "()I", net_minus1);
    register_native(N, "shouldShutdownWriteBeforeClose0", "()Z", net_true);
    register_native(N, "shouldSetBothIPv4AndIPv6Options0", "()Z", net_false);
    register_native(N, "canIPv6SocketJoinIPv4Group0", "()Z", net_false);
    register_native(N, "canJoin6WithIPv4Group0", "()Z", net_false);
    register_native(N, "canUseIPv6OptionsWithIPv4LocalAddress0", "()Z", net_false);
    register_native(N, "pollinValue", "()S", net_pollin);
    register_native(N, "polloutValue", "()S", net_pollout);
    register_native(N, "pollerrValue", "()S", net_pollerr);
    register_native(N, "pollhupValue", "()S", net_pollhup);
    register_native(N, "pollnvalValue", "()S", net_pollnval);
    register_native(N, "pollconnValue", "()S", net_pollconn);
    register_native(N, "socket0", "(ZZZZ)I", net_Net_socket0);
    snprintf(d, sizeof d, "(%sZZLjava/net/InetAddress;I)V", FD); register_native(N, "bind0", d, net_Net_bind0);
    snprintf(d, sizeof d, "(%sI)V", FD); register_native(N, "listen", d, net_Net_listen);
    snprintf(d, sizeof d, "(Z%sLjava/net/InetAddress;I)I", FD); register_native(N, "connect0", d, net_Net_connect0);
    snprintf(d, sizeof d, "(%s%s[Ljava/net/InetSocketAddress;)I", FD, FD); register_native(N, "accept", d, net_Net_accept);
    snprintf(d, sizeof d, "(%sI)V", FD); register_native(N, "shutdown", d, net_Net_shutdown);
    snprintf(d, sizeof d, "(%s)I", FD); register_native(N, "localPort", d, net_Net_localPort); register_native(N, "remotePort", d, net_Net_remotePort);
    snprintf(d, sizeof d, "(%s)Ljava/net/InetAddress;", FD); register_native(N, "localInetAddress", d, net_Net_localInetAddress); register_native(N, "remoteInetAddress", d, net_Net_remoteInetAddress);
    snprintf(d, sizeof d, "(%sZII)I", FD); register_native(N, "getIntOption0", d, net_Net_getIntOption0);
    snprintf(d, sizeof d, "(%sZIIIZ)V", FD); register_native(N, "setIntOption0", d, net_Net_setIntOption0);
    snprintf(d, sizeof d, "(%sIJ)I", FD); register_native(N, "poll", d, net_Net_poll);
    snprintf(d, sizeof d, "(%sJ)Z", FD); register_native(N, "pollConnect", d, net_Net_pollConnect);
    snprintf(d, sizeof d, "(%s)I", FD); register_native(N, "available", d, net_Net_available);
    snprintf(d, sizeof d, "(%s)Z", FD); register_native(N, "discardOOB", d, net_false);

    register_native(IO, "initIDs", "()V", net_noop);
    snprintf(d, sizeof d, "(%s)I", FD); register_native(IO, "fdVal", d, net_IOUtil_fdVal);
    snprintf(d, sizeof d, "(%sI)V", FD); register_native(IO, "setfdVal", d, net_IOUtil_setfdVal);
    snprintf(d, sizeof d, "(%sZ)V", FD); register_native(IO, "configureBlocking", d, net_IOUtil_configureBlocking);
    register_native(IO, "fdLimit", "()I", net_IOUtil_fdLimit);
    register_native(IO, "iovMax", "()I", net_IOUtil_iovMax);
    register_native(IO, "writevMax", "()J", net_IOUtil_writevMax);
    register_native(IO, "randomBytes", "([B)Z", net_false);
#ifndef _WIN32
    register_native(IO, "makePipe", "(Z)J", net_IOUtil_makePipe);
#endif
    register_native(IO, "write1", "(IB)I", net_IOUtil_write1);
    register_native(IO, "drain", "(I)Z", net_IOUtil_drain);
    register_native(IO, "drain1", "(I)I", net_IOUtil_drain1);

    snprintf(d, sizeof d, "(%sJI)I", FD); register_native(SD, "read0", d, net_SD_read0); register_native(SD, "write0", d, net_SD_write0);
    snprintf(d, sizeof d, "(%sJI)J", FD); register_native(SD, "readv0", d, net_SD_readv0); register_native(SD, "writev0", d, net_SD_writev0);
#ifdef _WIN32
    register_native(SD, "close0", "(I)V", net_SD_close0);
    register_native("sun/nio/ch/WEPoll", "eventSize", "()I", net_WEPoll_eventSize);
    register_native("sun/nio/ch/WEPoll", "eventsOffset", "()I", net_WEPoll_eventsOffset);
    register_native("sun/nio/ch/WEPoll", "dataOffset", "()I", net_WEPoll_dataOffset);
    register_native("sun/nio/ch/WEPoll", "create", "()J", net_WEPoll_create);
    register_native("sun/nio/ch/WEPoll", "close", "(J)V", net_WEPoll_close);
    register_native("sun/nio/ch/WEPoll", "ctl", "(JIJI)I", net_WEPoll_ctl);
    register_native("sun/nio/ch/WEPoll", "wait", "(JJII)I", net_WEPoll_wait);
    register_native("sun/nio/ch/WindowsSelectorImpl", "setWakeupSocket0", "(I)V", net_WSI_setWakeupSocket0);
    register_native("sun/nio/ch/WindowsSelectorImpl", "resetWakeupSocket0", "(I)V", net_WSI_resetWakeupSocket0);
    register_native("sun/nio/ch/WindowsSelectorImpl$SubSelector", "poll0", "(JI[I[I[IJJ)I", net_WSI_poll0);
#else
    register_native(UD, "init", "()V", net_UD_init);
    snprintf(d, sizeof d, "(%s)V", FD); register_native(UD, "close0", d, net_UD_close0); register_native(UD, "preClose0", d, net_UD_preClose0);
    register_native("sun/nio/ch/UnixFileDispatcherImpl", "closeIntFD", "(I)V", net_closeIntFD);
    register_native(NT, "init", "()V", net_NT_init);
    register_native(NT, "supportPendingSignals0", "()Z", net_false);
    register_native(NT, "current0", "()J", net_NT_current0);
    register_native(NT, "signal0", "(J)V", net_NT_signal0);
#endif
#ifdef __APPLE__
    register_native("sun/nio/ch/KQueue", "keventSize", "()I", net_KQueue_keventSize);
    register_native("sun/nio/ch/KQueue", "identOffset", "()I", net_KQueue_identOffset);
    register_native("sun/nio/ch/KQueue", "filterOffset", "()I", net_KQueue_filterOffset);
    register_native("sun/nio/ch/KQueue", "flagsOffset", "()I", net_KQueue_flagsOffset);
    register_native("sun/nio/ch/KQueue", "create", "()I", net_KQueue_create);
    register_native("sun/nio/ch/KQueue", "register", "(IIII)I", net_KQueue_register);
    register_native("sun/nio/ch/KQueue", "poll", "(IJIJ)I", net_KQueue_poll);
#endif
#ifdef __linux__
    register_native("sun/nio/ch/EPoll", "eventSize", "()I", net_EPoll_eventSize);
    register_native("sun/nio/ch/EPoll", "eventsOffset", "()I", net_EPoll_eventsOffset);
    register_native("sun/nio/ch/EPoll", "dataOffset", "()I", net_EPoll_dataOffset);
    register_native("sun/nio/ch/EPoll", "create", "()I", net_EPoll_create);
    register_native("sun/nio/ch/EPoll", "ctl", "(IIII)I", net_EPoll_ctl);
    register_native("sun/nio/ch/EPoll", "wait", "(IJII)I", net_EPoll_wait);
    register_native("sun/nio/ch/EventFD", "eventfd0", "()I", net_EventFD_eventfd0);
    register_native("sun/nio/ch/EventFD", "set0", "(I)I", net_EventFD_set0);
#endif
    register_native("java/net/InetAddress", "init", "()V", net_noop);
    register_native("java/net/Inet4Address", "init", "()V", net_noop);
    register_native("java/net/Inet6Address", "init", "()V", net_noop);
    register_native("java/net/InetAddress", "isIPv4Available", "()Z", net_true);
    register_native("java/net/InetAddress", "isIPv6Supported", "()Z", net_false);
    register_native("java/net/Inet4AddressImpl", "getLocalHostName", "()Ljava/lang/String;", net_Inet4Impl_getLocalHostName);
    register_native("java/net/Inet4AddressImpl", "getHostByAddr", "([B)Ljava/lang/String;", net_Inet4Impl_getHostByAddr);
    register_native("java/net/Inet4AddressImpl", "lookupAllHostAddr", "(Ljava/lang/String;)[Ljava/net/InetAddress;", net_Inet4Impl_lookupAllHostAddr);
    register_native("java/net/Inet4AddressImpl", "isReachable0", "([BI[BI)Z", net_false);
}
