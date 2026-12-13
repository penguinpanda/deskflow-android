// uinput probe: does a uinput-created stylus get treated as internal (rotated) by the system?
// Creates an absolute pen device and serves a tiny line protocol on 127.0.0.1:24803:
//   H <x> <y>   hover      (x,y in 0..32767)
//   T <x> <y>   touch down
//   U           lift
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <fcntl.h>
#include <errno.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <netinet/in.h>
#include <arpa/inet.h>
#include <linux/uinput.h>

static int ufd = -1;

static void emit(int type, int code, int value) {
    struct input_event ev;
    memset(&ev, 0, sizeof(ev));
    ev.type = type;
    ev.code = code;
    ev.value = value;
    if (write(ufd, &ev, sizeof(ev)) < 0) {
        fprintf(stderr, "[pen-probe] write event failed: %s\n", strerror(errno));
    }
}

static void syn(void) { emit(EV_SYN, SYN_REPORT, 0); }

static void move_to(int x, int y, int tip) {
    emit(EV_ABS, ABS_X, x);
    emit(EV_ABS, ABS_Y, y);
    emit(EV_ABS, ABS_PRESSURE, tip ? 200 : 0);
    emit(EV_KEY, BTN_TOOL_PEN, 1);
    emit(EV_KEY, BTN_TOUCH, tip ? 1 : 0);
    syn();
}

static void lift(void) {
    emit(EV_KEY, BTN_TOUCH, 0);
    emit(EV_ABS, ABS_PRESSURE, 0);
    emit(EV_KEY, BTN_TOOL_PEN, 0);
    syn();
}

static int create_device(void) {
    ufd = open("/dev/uinput", O_WRONLY | O_NONBLOCK);
    if (ufd < 0) {
        fprintf(stderr, "[pen-probe] open /dev/uinput failed: %s\n", strerror(errno));
        return -1;
    }
    ioctl(ufd, UI_SET_EVBIT, EV_KEY);
    ioctl(ufd, UI_SET_EVBIT, EV_ABS);
    ioctl(ufd, UI_SET_EVBIT, EV_SYN);
    ioctl(ufd, UI_SET_KEYBIT, BTN_TOOL_PEN);
    ioctl(ufd, UI_SET_KEYBIT, BTN_TOUCH);
    ioctl(ufd, UI_SET_KEYBIT, BTN_STYLUS);
    ioctl(ufd, UI_SET_ABSBIT, ABS_X);
    ioctl(ufd, UI_SET_ABSBIT, ABS_Y);
    ioctl(ufd, UI_SET_ABSBIT, ABS_PRESSURE);

    struct uinput_abs_setup abs_setup;
    memset(&abs_setup, 0, sizeof(abs_setup));

    abs_setup.code = ABS_X;
    abs_setup.absinfo.minimum = 0;
    abs_setup.absinfo.maximum = 32767;
    ioctl(ufd, UI_ABS_SETUP, &abs_setup);

    abs_setup.code = ABS_Y;
    abs_setup.absinfo.minimum = 0;
    abs_setup.absinfo.maximum = 32767;
    ioctl(ufd, UI_ABS_SETUP, &abs_setup);

    abs_setup.code = ABS_PRESSURE;
    abs_setup.absinfo.minimum = 0;
    abs_setup.absinfo.maximum = 255;
    ioctl(ufd, UI_ABS_SETUP, &abs_setup);

    struct uinput_setup setup;
    memset(&setup, 0, sizeof(setup));
    snprintf(setup.name, UINPUT_MAX_NAME_SIZE, "Deskflow Virtual Pen U");
    setup.id.bustype = BUS_USB;
    setup.id.vendor = 0x1d6b;
    setup.id.product = 0x0105;
    setup.id.version = 0x0100;
    if (ioctl(ufd, UI_DEV_SETUP, &setup) < 0) {
        fprintf(stderr, "[pen-probe] UI_DEV_SETUP failed: %s\n", strerror(errno));
        return -1;
    }
    if (ioctl(ufd, UI_DEV_CREATE) < 0) {
        fprintf(stderr, "[pen-probe] UI_DEV_CREATE failed: %s\n", strerror(errno));
        return -1;
    }
    return 0;
}

int main(void) {
    setvbuf(stdout, NULL, _IONBF, 0);
    printf("[pen-probe] starting\n");
    if (create_device() < 0) return 1;
    printf("[pen-probe] device created\n");

    int srv = socket(AF_INET, SOCK_STREAM, 0);
    int one = 1;
    setsockopt(srv, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));
    struct sockaddr_in addr;
    memset(&addr, 0, sizeof(addr));
    addr.sin_family = AF_INET;
    addr.sin_port = htons(24803);
    addr.sin_addr.s_addr = inet_addr("127.0.0.1");
    if (bind(srv, (struct sockaddr *)&addr, sizeof(addr)) < 0) {
        fprintf(stderr, "[pen-probe] bind failed: %s\n", strerror(errno));
        return 1;
    }
    listen(srv, 4);
    printf("[pen-probe] listening on 127.0.0.1:24803\n");

    for (;;) {
        int c = accept(srv, NULL, NULL);
        if (c < 0) continue;
        FILE *in = fdopen(c, "r");
        FILE *out = fdopen(dup(c), "w");
        if (!in || !out) { close(c); continue; }
        fputs("READY\n", out);
        fflush(out);
        char line[128];
        while (fgets(line, sizeof(line), in)) {
            char cmd = line[0];
            int x = 16384, y = 16384;
            if (cmd == 'H' || cmd == 'T') {
                sscanf(line + 1, "%d %d", &x, &y);
                move_to(x, y, cmd == 'T');
                printf("[pen-probe] %c %d %d\n", cmd, x, y);
            } else if (cmd == 'U') {
                lift();
                printf("[pen-probe] U\n");
            }
            fflush(stdout);
        }
        fclose(in);
        close(c);
    }
    return 0;
}
