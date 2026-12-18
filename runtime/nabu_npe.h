/* Helpful NullPointerException messages (JEP 358): what the instruction was doing and, when it can be told, where the null came from.
 * The stack before the failing instruction is simulated from the start of the method along the code, each entry holding a text that
 * says where the value came from (a local, a field, an element, the return value of a call). Entries after a branch target are
 * unknown, so the message then names the action only ("Cannot invoke "String.length()""). Included by nabu_interpreter.c. */
#ifndef NABU_NPE_H
#define NABU_NPE_H

typedef struct { char d[200]; int cat; int ret; } npe_ent_t;
#define NPE_BASE 40
#define NPE_MAX 400

static void npe_cls(const char *internal, char *out, size_t cap) {
    snprintf(out, cap, "%s", internal);
    for (char *q = out; *q; q++) if (*q == '/') *q = '.';
    if (strcmp(out, "java.lang.String") == 0) snprintf(out, cap, "String");
    else if (strcmp(out, "java.lang.Object") == 0) snprintf(out, cap, "Object");
}
/* one type of a descriptor as Java writes it; advances *p */
static void npe_jtype(const char **p, char *out, size_t cap) {
    int dims = 0; char tmp[160];
    while (**p == '[') { dims++; (*p)++; }
    switch (**p) {
        case 'I': strcpy(tmp, "int"); break;     case 'J': strcpy(tmp, "long"); break;   case 'Z': strcpy(tmp, "boolean"); break;
        case 'B': strcpy(tmp, "byte"); break;    case 'C': strcpy(tmp, "char"); break;   case 'S': strcpy(tmp, "short"); break;
        case 'F': strcpy(tmp, "float"); break;   case 'D': strcpy(tmp, "double"); break; case 'V': strcpy(tmp, "void"); break;
        case 'L': {
            const char *e = strchr(*p, ';'); size_t n = e != NULL ? (size_t)(e - *p - 1) : 0;
            if (n >= sizeof tmp - 1) n = sizeof tmp - 2;
            char in[160]; memcpy(in, *p + 1, n); in[n] = 0; npe_cls(in, tmp, sizeof tmp);
            *p = e != NULL ? e : *p + strlen(*p) - 1; break;
        }
        default: tmp[0] = 0; return;
    }
    (*p)++;
    snprintf(out, cap, "%s", tmp);
    for (int i = 0; i < dims && strlen(out) + 3 < cap; i++) strcat(out, "[]");
}
/* "Cls.name(T1, T2)" */
static void npe_meth(const char *cls, const char *name, const char *desc, char *out, size_t cap) {
    char c[160]; npe_cls(cls, c, sizeof c);
    snprintf(out, cap, "%s.%s(", c, name);
    const char *p = strchr(desc, '('); p = p != NULL ? p + 1 : desc;
    int first = 1;
    while (*p != ')' && *p != 0) {
        char t[160]; t[0] = 0; npe_jtype(&p, t, sizeof t);
        if (t[0] == 0) break;
        if (!first) strncat(out, ", ", cap - strlen(out) - 1);
        strncat(out, t, cap - strlen(out) - 1); first = 0;
    }
    strncat(out, ")", cap - strlen(out) - 1);
}
static int npe_nparams(const char *desc) {
    const char *p = strchr(desc, '('); p = p != NULL ? p + 1 : desc; int n = 0;
    while (*p != ')' && *p != 0) { char t[160]; t[0] = 0; npe_jtype(&p, t, sizeof t); if (t[0] == 0) break; n++; }
    return n;
}
static void npe_local(nabu_interp_method_t *m, int slot, char *out, size_t cap) {
    int is_static = (m->access & 0x0008) != 0;
    if (!is_static && slot == 0) { snprintf(out, cap, "this"); return; }
    int cur = is_static ? 0 : 1, k = 1;
    const char *p = m->desc != NULL ? strchr(m->desc, '(') : NULL; p = p != NULL ? p + 1 : "";
    while (*p != ')' && *p != 0) {
        char c = *p; char t[160]; t[0] = 0; npe_jtype(&p, t, sizeof t);
        if (t[0] == 0) break;
        int wide = (c == 'J' || c == 'D');
        if (slot == cur) { snprintf(out, cap, "<parameter%d>", k); return; }
        cur += wide ? 2 : 1; k++;
    }
    snprintf(out, cap, "<local%d>", slot);
}
static int npe_i16(const unsigned char *c, int i) { return (short)((c[i] << 8) | c[i + 1]); }
static int npe_i32(const unsigned char *c, int i) { return (int)(((unsigned)c[i] << 24) | (c[i + 1] << 16) | (c[i + 2] << 8) | c[i + 3]); }

/* Simulates the code from 0 up to `target`; tg marks the branch targets (found in the first pass). Returns the stack depth
 * (index of the next free entry) or -1 when the code cannot be followed. */
static int npe_sim(nabu_interp_method_t *m, int target, npe_ent_t *st, unsigned char *tg, int collect) {
    const unsigned char *c = m->code; int n = (int)m->code_len;
    int sp = NPE_BASE, pc = 0, dead = 0;
    nabu_cp *cp = m->const_pool;
    for (int i = 0; i < NPE_MAX; i++) { st[i].d[0] = 0; st[i].cat = 1; st[i].ret = 0; }
#define NPE_PUSH(text, ct, rt) do { if (sp >= NPE_MAX - 2) return -1; st[sp].cat = (ct); st[sp].ret = (rt); snprintf(st[sp].d, sizeof st[sp].d, "%s", (text)); sp++; } while (0)
#define NPE_PUSHU(ct) NPE_PUSH("", (ct), 0)
#define NPE_POP(k) do { sp -= (k); if (sp < 0) return -1; } while (0)
    while (pc < target) {
        if (pc >= n) return -1;
        int is_h = 0;
        for (int h = 0; h < m->exc_count; h++) if (m->exc_handler_pc[h] == pc) is_h = 1;
        if (!collect && (tg[pc] || is_h || dead)) {
            if (dead || is_h) sp = NPE_BASE;
            for (int i = 0; i < NPE_MAX; i++) { st[i].d[0] = 0; st[i].ret = 0; }
            if (is_h) NPE_PUSHU(1);
        }
        dead = 0;
        int op = c[pc], len = 1;
        char b[200], b2[200];
        if (op == 0x00) { }
        else if (op == 0x01) NPE_PUSH("null", 1, 0);
        else if (op >= 0x02 && op <= 0x08) { snprintf(b, sizeof b, "%d", op - 3); NPE_PUSH(b, 1, 0); }
        else if (op == 0x09 || op == 0x0a) NPE_PUSHU(2);
        else if (op >= 0x0b && op <= 0x0d) NPE_PUSHU(1);
        else if (op == 0x0e || op == 0x0f) NPE_PUSHU(2);
        else if (op == 0x10) { snprintf(b, sizeof b, "%d", (signed char)c[pc + 1]); NPE_PUSH(b, 1, 0); len = 2; }
        else if (op == 0x11) { snprintf(b, sizeof b, "%d", npe_i16(c, pc + 1)); NPE_PUSH(b, 1, 0); len = 3; }
        else if (op == 0x12) { NPE_PUSHU(1); len = 2; }
        else if (op == 0x13) { NPE_PUSHU(1); len = 3; }
        else if (op == 0x14) { NPE_PUSHU(2); len = 3; }
        else if (op >= 0x15 && op <= 0x19) { npe_local(m, c[pc + 1], b, sizeof b); NPE_PUSH(b, (op == 0x16 || op == 0x18) ? 2 : 1, 0); len = 2; }
        else if (op >= 0x1a && op <= 0x2d) { int g = (op - 0x1a) / 4, s = (op - 0x1a) % 4; npe_local(m, s, b, sizeof b); NPE_PUSH(b, (g == 1 || g == 3) ? 2 : 1, 0); }
        else if (op >= 0x2e && op <= 0x35) {
            NPE_POP(2);
            npe_ent_t *a = &st[sp], *ix = &st[sp + 1];
            if (op == 0x32 && a->d[0] && ix->d[0]) { snprintf(b, sizeof b, "%s[%s]", a->d, ix->d); NPE_PUSH(b, 1, 0); }
            else NPE_PUSHU((op == 0x2f || op == 0x31) ? 2 : 1);
        }
        else if (op >= 0x36 && op <= 0x3a) { NPE_POP(1); len = 2; }
        else if (op >= 0x3b && op <= 0x4e) NPE_POP(1);
        else if (op >= 0x4f && op <= 0x56) NPE_POP(3);
        else if (op == 0x57) NPE_POP(1);
        else if (op == 0x58) { if (sp < 1) return -1; if (st[sp - 1].cat == 2) NPE_POP(1); else NPE_POP(2); }
        else if (op == 0x59) { if (sp < 1) return -1; st[sp] = st[sp - 1]; sp++; }
        else if (op == 0x5a) { if (sp < 2) return -1; npe_ent_t v1 = st[sp - 1], v2 = st[sp - 2]; st[sp - 2] = v1; st[sp - 1] = v2; st[sp] = v1; sp++; }
        else if (op == 0x5b) {
            if (sp < 3) return -1;
            if (st[sp - 2].cat == 2) { npe_ent_t v1 = st[sp - 1], v2 = st[sp - 2]; st[sp - 2] = v1; st[sp - 1] = v2; st[sp] = v1; sp++; }
            else { npe_ent_t v1 = st[sp - 1], v2 = st[sp - 2], v3 = st[sp - 3]; st[sp - 3] = v1; st[sp - 2] = v3; st[sp - 1] = v2; st[sp] = v1; sp++; }
        }
        else if (op == 0x5c) {
            if (sp < 2) return -1;
            if (st[sp - 1].cat == 2) { st[sp] = st[sp - 1]; sp++; }
            else { st[sp] = st[sp - 2]; st[sp + 1] = st[sp - 1]; sp += 2; }
        }
        else if (op == 0x5d) {
            if (sp < 3) return -1;
            if (st[sp - 1].cat == 2) { npe_ent_t v1 = st[sp - 1], v2 = st[sp - 2]; st[sp - 2] = v1; st[sp - 1] = v2; st[sp] = v1; sp++; }
            else { npe_ent_t v1 = st[sp - 1], v2 = st[sp - 2], v3 = st[sp - 3]; st[sp - 3] = v2; st[sp - 2] = v1; st[sp - 1] = v3; st[sp] = v2; st[sp + 1] = v1; sp += 2; }
        }
        else if (op == 0x5e) return -1;
        else if (op == 0x5f) { if (sp < 2) return -1; npe_ent_t t = st[sp - 1]; st[sp - 1] = st[sp - 2]; st[sp - 2] = t; }
        else if (op >= 0x60 && op <= 0x73) { NPE_POP(2); NPE_PUSHU(((op - 0x60) % 4 == 1 || (op - 0x60) % 4 == 3) ? 2 : 1); }
        else if (op >= 0x74 && op <= 0x77) { NPE_POP(1); NPE_PUSHU((op == 0x75 || op == 0x77) ? 2 : 1); }
        else if (op >= 0x78 && op <= 0x83) { NPE_POP(2); NPE_PUSHU((op % 2 == 1) ? 2 : 1); }   /* long forms are the odd ones */
        else if (op == 0x84) len = 3;
        else if (op >= 0x85 && op <= 0x93) {
            static const unsigned char wide_res[] = {2,1,2, 1,1,2, 1,2,2, 1,2,1, 1,1,1};   /* i2l i2f i2d l2i l2f l2d f2i f2l f2d d2i d2l d2f i2b i2c i2s */
            NPE_POP(1); NPE_PUSHU(wide_res[op - 0x85]);
        }
        else if (op >= 0x94 && op <= 0x98) { NPE_POP(2); NPE_PUSHU(1); }
        else if ((op >= 0x99 && op <= 0x9e) || op == 0xc6 || op == 0xc7) { NPE_POP(1); len = 3; if (collect || 1) { int t = pc + npe_i16(c, pc + 1); if (t >= 0 && t < n) tg[t] = 1; } }
        else if (op >= 0x9f && op <= 0xa6) { NPE_POP(2); len = 3; int t = pc + npe_i16(c, pc + 1); if (t >= 0 && t < n) tg[t] = 1; }
        else if (op == 0xa7) { len = 3; dead = 1; int t = pc + npe_i16(c, pc + 1); if (t >= 0 && t < n) tg[t] = 1; }
        else if (op == 0xc8) { len = 5; dead = 1; int t = pc + npe_i32(c, pc + 1); if (t >= 0 && t < n) tg[t] = 1; }
        else if (op == 0xaa || op == 0xab) {
            int base = pc + 1 + ((4 - ((pc + 1) % 4)) % 4);
            if (base + 12 > n) return -1;
            NPE_POP(1); dead = 1;
            int d = pc + npe_i32(c, base); if (d >= 0 && d < n) tg[d] = 1;
            if (op == 0xaa) {
                int lo = npe_i32(c, base + 4), hi = npe_i32(c, base + 8), cnt = hi - lo + 1;
                if (cnt < 0 || cnt > 100000 || base + 12 + 4 * cnt > n) return -1;
                for (int i = 0; i < cnt; i++) { int t = pc + npe_i32(c, base + 12 + 4 * i); if (t >= 0 && t < n) tg[t] = 1; }
                len = base + 12 + 4 * cnt - pc;
            } else {
                int np = npe_i32(c, base + 4);
                if (np < 0 || np > 100000 || base + 8 + 8 * np > n) return -1;
                for (int i = 0; i < np; i++) { int t = pc + npe_i32(c, base + 12 + 8 * i); if (t >= 0 && t < n) tg[t] = 1; }
                len = base + 8 + 8 * np - pc;
            }
        }
        else if (op >= 0xac && op <= 0xb0) { NPE_POP(1); dead = 1; }
        else if (op == 0xb1) dead = 1;
        else if (op == 0xb2 || op == 0xb4 || op == 0xb3 || op == 0xb5) {
            int idx = (c[pc + 1] << 8) | c[pc + 2]; len = 3;
            if (cp == NULL || idx <= 0 || idx >= cp->count) return -1;
            nabu_cp_entry *e = &cp->entries[idx];
            char *cn = nabu_cp_class_name(cp, e->ref_class), *fn = nabu_cp_utf8(cp, cp->entries[e->ref_nat].nat_name), *fd = nabu_cp_utf8(cp, cp->entries[e->ref_nat].nat_desc);
            if (cn == NULL || fn == NULL || fd == NULL) return -1;
            int ct = (fd[0] == 'J' || fd[0] == 'D') ? 2 : 1;
            if (op == 0xb2) { npe_cls(cn, b2, sizeof b2); snprintf(b, sizeof b, "%s.%s", b2, fn); NPE_PUSH(b, ct, 0); }
            else if (op == 0xb3) NPE_POP(1);
            else if (op == 0xb5) NPE_POP(2);
            else { NPE_POP(1); if (st[sp].d[0]) { snprintf(b, sizeof b, "%s.%s", st[sp].d, fn); NPE_PUSH(b, ct, 0); } else NPE_PUSHU(ct); }
        }
        else if (op >= 0xb6 && op <= 0xba) {
            int idx = (c[pc + 1] << 8) | c[pc + 2]; len = (op == 0xb9 || op == 0xba) ? 5 : 3;
            if (cp == NULL || idx <= 0 || idx >= cp->count) return -1;
            nabu_cp_entry *e = &cp->entries[idx];
            char *cn = op == 0xba ? NULL : nabu_cp_class_name(cp, e->ref_class);
            int nat = e->ref_nat;
            char *mn = nabu_cp_utf8(cp, cp->entries[nat].nat_name), *md = nabu_cp_utf8(cp, cp->entries[nat].nat_desc);
            if (mn == NULL || md == NULL || (op != 0xba && cn == NULL)) return -1;
            NPE_POP(npe_nparams(md) + (op == 0xb8 || op == 0xba ? 0 : 1));
            const char *r = strchr(md, ')'); r = r != NULL ? r + 1 : "V";
            if (*r != 'V') {
                int ct = (*r == 'J' || *r == 'D') ? 2 : 1;
                if (cn != NULL) { npe_meth(cn, mn, md, b, sizeof b); NPE_PUSH(b, ct, 1); } else NPE_PUSHU(ct);
            }
        }
        else if (op == 0xbb) { NPE_PUSHU(1); len = 3; }
        else if (op == 0xbc) { NPE_POP(1); NPE_PUSHU(1); len = 2; }
        else if (op == 0xbd) { NPE_POP(1); NPE_PUSHU(1); len = 3; }
        else if (op == 0xbe) { NPE_POP(1); NPE_PUSHU(1); }
        else if (op == 0xbf) { NPE_POP(1); dead = 1; }
        else if (op == 0xc0) len = 3;
        else if (op == 0xc1) { NPE_POP(1); NPE_PUSHU(1); len = 3; }
        else if (op == 0xc2 || op == 0xc3) NPE_POP(1);
        else if (op == 0xc4) {
            int op2 = c[pc + 1];
            if (op2 == 0x84) len = 6;
            else {
                len = 4; int slot = (c[pc + 2] << 8) | c[pc + 3];
                if (op2 >= 0x15 && op2 <= 0x19) { npe_local(m, slot, b, sizeof b); NPE_PUSH(b, (op2 == 0x16 || op2 == 0x18) ? 2 : 1, 0); }
                else if (op2 >= 0x36 && op2 <= 0x3a) NPE_POP(1);
                else return -1;
            }
        }
        else if (op == 0xc5) { NPE_POP(c[pc + 3]); NPE_PUSHU(1); len = 4; }
        else return -1;
        pc += len;
    }
    return pc == target ? sp : -1;
}

/* The message for the null operand of the instruction the frame is at, or NULL (malloc'd). */
static char *npe_message(nabu_interp_frame_t *fr) {
    nabu_interp_method_t *m = fr != NULL ? fr->method : NULL;
    if (m == NULL || m->code == NULL || m->is_native || m->const_pool == NULL) return NULL;
    int target = fr->op_pc;
    if (target < 0 || target >= (int)m->code_len) return NULL;
    int op = m->code[target], depth = 0;
    char act[400]; act[0] = 0;
    nabu_cp *cp = m->const_pool;
    if (op == 0xb4 || op == 0xb5 || (op >= 0xb6 && op <= 0xb7) || op == 0xb9) {
        int idx = (m->code[target + 1] << 8) | m->code[target + 2];
        if (idx <= 0 || idx >= cp->count) return NULL;
        nabu_cp_entry *e = &cp->entries[idx];
        char *cn = nabu_cp_class_name(cp, e->ref_class), *nm = nabu_cp_utf8(cp, cp->entries[e->ref_nat].nat_name), *ds = nabu_cp_utf8(cp, cp->entries[e->ref_nat].nat_desc);
        if (cn == NULL || nm == NULL || ds == NULL) return NULL;
        if (op == 0xb4) snprintf(act, sizeof act, "Cannot read field \"%s\"", nm);
        else if (op == 0xb5) { snprintf(act, sizeof act, "Cannot assign field \"%s\"", nm); depth = 1; }
        else { char mm[300]; npe_meth(cn, nm, ds, mm, sizeof mm); snprintf(act, sizeof act, "Cannot invoke \"%s\"", mm); depth = npe_nparams(ds); }
    } else if (op == 0xbe) snprintf(act, sizeof act, "Cannot read the array length");
    else if (op >= 0x2e && op <= 0x35) {
        static const char *tn[] = {"int", "long", "float", "double", "object", "byte/boolean", "char", "short"};
        snprintf(act, sizeof act, "Cannot load from %s array", tn[op - 0x2e]); depth = 1;
    } else if (op >= 0x4f && op <= 0x56) {
        static const char *tn[] = {"int", "long", "float", "double", "object", "byte/boolean", "char", "short"};
        snprintf(act, sizeof act, "Cannot store to %s array", tn[op - 0x4f]); depth = 2;
    } else if (op == 0xbf) snprintf(act, sizeof act, "Cannot throw exception");
    else if (op == 0xc2) snprintf(act, sizeof act, "Cannot enter synchronized block");
    else if (op == 0xc3) snprintf(act, sizeof act, "Cannot exit synchronized block");
    else return NULL;
    npe_ent_t *st = (npe_ent_t *)malloc(sizeof(npe_ent_t) * NPE_MAX);
    unsigned char *tg = (unsigned char *)calloc((size_t)m->code_len + 1, 1);
    if (st == NULL || tg == NULL) { free(st); free(tg); return NULL; }
    for (int h = 0; h < m->exc_count; h++) if (m->exc_handler_pc[h] >= 0 && m->exc_handler_pc[h] < (int)m->code_len) tg[m->exc_handler_pc[h]] = 1;
    npe_sim(m, target, st, tg, 1);   /* first pass: the branch targets */
    int sp = npe_sim(m, target, st, tg, 0);
    char *out = NULL;
    if (sp - 1 - depth >= 0 && sp >= 0 && st[sp - 1 - depth].d[0]) {
        npe_ent_t *e = &st[sp - 1 - depth];
        size_t cap = strlen(act) + strlen(e->d) + 64; out = (char *)malloc(cap);
        if (out != NULL) snprintf(out, cap, e->ret ? "%s because the return value of \"%s\" is null" : "%s because \"%s\" is null", act, e->d);
    } else out = strdup(act);
    free(st); free(tg);
    return out;
}
#endif
