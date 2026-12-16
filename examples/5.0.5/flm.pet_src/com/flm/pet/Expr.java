package com.flm.pet;

import java.util.ArrayList;
import java.util.HashMap;

/**
 * 桌宠动画表达式引擎 —— <b>自己写的解释器</b>，不是 Python、不是 JVM、更不是 C++。
 *
 * <h3>为什么不用真语言（这是安全问题，不是偷懒）</h3>
 * 用户要的是"能写动画表达式，python/java/c++ 都行"。但如果插件真的去跑 Python/编译 C++，
 * 那么任何下载了桌宠包的人都等于把"以 FLM 权限执行任意代码"的能力发出去 —— 桌宠包是**别人做的文件**，
 * 这与"桌宠包要宽松、但绝不能变成可执行代码的容器"直接冲突。
 *
 * 所以这里做的是**同一套语法的方言**：词法/语法同时接受 Python、Java、C 三种写法的常见习惯，
 * 编成一棵我们自己的 AST，在一个封闭环境里求值 ——
 * <ul>
 *   <li>没有字符串、没有反射、没有类/对象、没有 import / 文件 / 网络 / 线程；</li>
 *   <li>函数只有白名单里那几个数学函数；</li>
 *   <li>循环是真的，但有**步数预算**（{@link #MAX_STEPS}），超了当帧直接放弃求值（不卡桌面）；</li>
 *   <li>表达式长度上限 {@link #MAX_LEN}，防止有人塞一兆字符进来解析卡死。</li>
 * </ul>
 * 一句话：能算的东西和 C 里的算术表达式一样多，能"做事"的范围是零。
 *
 * <h3>三种语言怎么写都行</h3>
 * <pre>
 *   C / Java 风格 :  if (beat % 1 &lt; 0.5) { frame = 1; } else { frame = 2; }
 *   Python 风格   :  frame = 1 if beat % 1 &lt; 0.5 else 2      # 行内 if
 *                    x = 2 and 3   → 这里 and/or/not 都认
 *   共同支持      :  + - * / % ^  () 比较  ?:  ++ --  += -=   // 与 # 注释
 * </pre>
 *
 * <h3>能读什么、能写什么</h3>
 * 输入变量（每帧由 {@link PetAnimator} 填好，只读）：
 * <table>
 *   <tr><td>beat</td><td>绝对拍位（跟音乐走，暂停时不动）</td></tr>
 *   <tr><td>phase</td><td>0..1，在一轮动画里的位置（beatsPerLoop 归一化）</td></tr>
 *   <tr><td>bpm</td><td>速度；读不到时是 120</td></tr>
 *   <tr><td>playing</td><td>1 = 引擎在播，0 = 停</td></tr>
 *   <tr><td>t</td><td>桌宠自己跑的秒数（不受暂停影响，做待机小动作很有用）</td></tr>
 *   <tr><td>frames</td><td>这个桌宠实际有几帧</td></tr>
 *   <tr><td>size</td><td>当前显示边长（px）</td></tr>
 *   <tr><td>framePrev</td><td>上一帧的帧号（0 基），做"只在变化时"的判断</td></tr>
 *   <tr><td>bar</td><td>第几小节；beatInBar</td><td>小节内第几拍</td></tr>
 * </table>
 * 输出变量（写这些才有用）：<code>frame</code>（帧号，0 基）、<code>dx</code> <code>dy</code>（偏移 px）、
 * <code>rot</code>（度）、<code>scale</code>（1 = 原始大小）、<code>alpha</code>（0..1）。
 *
 * <p>每个桌宠包一份表达式，存在 pet.json 的 <code>animation.expr</code>；
 * 插件设置页也可以临时覆盖（存在插件 data/settings.json）。
 */
public final class Expr {

    /** 表达式长度上限（字符）。 */
    public static final int MAX_LEN = 6000;
    /** 一次求值最多跑多少步（每条指令算一步）。 */
    public static final int MAX_STEPS = 12000;

    /* ======================================================== 语法树 */
    private static abstract class Node {
        abstract double eval(Env e);
    }

    /** 求值环境：变量表 + 步数预算 + 随机数种子。 */
    public static final class Env {
        public final HashMap<String, Double> vars = new HashMap<String, Double>();
        public int steps = 0;
        public long seed = 1;

        public double get(String k) {
            Double d = vars.get(k);
            return d == null ? 0.0 : d.doubleValue();
        }

        public void set(String k, double v) {
            vars.put(k, Double.valueOf(v));
        }

        boolean tick() {
            steps++;
            return steps <= MAX_STEPS;
        }
    }

    private static final class Num extends Node {
        final double v;
        Num(double v) { this.v = v; }
        double eval(Env e) { return v; }
    }

    private static final class Var extends Node {
        final String name;
        Var(String n) { name = n; }
        double eval(Env e) { return e.get(name); }
    }

    private static final class Un extends Node {
        final char op;
        final Node a;
        Un(char op, Node a) { this.op = op; this.a = a; }
        double eval(Env e) {
            if (!e.tick()) throw new Stop();
            double v = a.eval(e);
            return op == '-' ? -v : (op == '!' ? (v == 0 ? 1 : 0) : v);
        }
    }

    private static final class Bin extends Node {
        final char op;
        final Node a, b;
        Bin(char op, Node a, Node b) { this.op = op; this.a = a; this.b = b; }
        double eval(Env e) {
            if (!e.tick()) throw new Stop();
            double x = a.eval(e);
            if (op == '&') return (x != 0 && b.eval(e) != 0) ? 1 : 0;
            if (op == '|') return (x != 0 || b.eval(e) != 0) ? 1 : 0;
            double y = b.eval(e);
            switch (op) {
                case '+': return x + y;
                case '-': return x - y;
                case '*': return x * y;
                case '/': return y == 0 ? 0 : x / y;
                case '%': return y == 0 ? 0 : x % y;
                case '^': return Math.pow(x, y);
                case '<': return x < y ? 1 : 0;
                case '>': return x > y ? 1 : 0;
                case 'l': return x <= y ? 1 : 0;
                case 'g': return x >= y ? 1 : 0;
                case '=': return x == y ? 1 : 0;
                case '!': return x != y ? 1 : 0;
            }
            return 0;
        }
    }

    private static final class Ter extends Node {
        final Node c, a, b;
        Ter(Node c, Node a, Node b) { this.c = c; this.a = a; this.b = b; }
        double eval(Env e) {
            if (!e.tick()) throw new Stop();
            return c.eval(e) != 0 ? a.eval(e) : b.eval(e);
        }
    }

    private static final class Call extends Node {
        final String fn;
        final Node[] args;
        Call(String fn, Node[] args) { this.fn = fn; this.args = args; }
        double eval(Env e) {
            if (!e.tick()) throw new Stop();
            double[] v = new double[args.length];
            for (int i = 0; i < args.length; i++) v[i] = args[i].eval(e);
            return call(fn, v, e);
        }
    }

    private static double call(String fn, double[] a, Env e) {
        int n = a.length;
        if (fn.equals("abs")) return Math.abs(a[0]);
        if (fn.equals("sin")) return Math.sin(a[0]);
        if (fn.equals("cos")) return Math.cos(a[0]);
        if (fn.equals("tan")) return Math.tan(a[0]);
        if (fn.equals("asin")) return Math.asin(a[0]);
        if (fn.equals("acos")) return Math.acos(a[0]);
        if (fn.equals("atan")) return Math.atan(a[0]);
        if (fn.equals("atan2")) return Math.atan2(a[0], n > 1 ? a[1] : 1);
        if (fn.equals("floor")) return Math.floor(a[0]);
        if (fn.equals("ceil")) return Math.ceil(a[0]);
        if (fn.equals("round")) return Math.floor(a[0] + 0.5);
        if (fn.equals("sqrt")) return a[0] <= 0 ? 0 : Math.sqrt(a[0]);
        if (fn.equals("pow")) return Math.pow(a[0], n > 1 ? a[1] : 2);
        if (fn.equals("exp")) return Math.exp(Math.min(30, a[0]));
        if (fn.equals("log")) return a[0] <= 0 ? 0 : Math.log(a[0]);
        if (fn.equals("log2")) return a[0] <= 0 ? 0 : Math.log(a[0]) / 0.6931471805599453;
        if (fn.equals("min")) { double m = a[0]; for (int i = 1; i < n; i++) m = Math.min(m, a[i]); return m; }
        if (fn.equals("max")) { double m = a[0]; for (int i = 1; i < n; i++) m = Math.max(m, a[i]); return m; }
        if (fn.equals("clamp")) {
            double lo = n > 1 ? a[1] : 0, hi = n > 2 ? a[2] : 1;
            return a[0] < lo ? lo : (a[0] > hi ? hi : a[0]);
        }
        if (fn.equals("lerp")) return a[0] + ((n > 2 ? a[2] : 1) - a[0]) * (n > 1 ? a[1] : 0);
        if (fn.equals("step")) return a[1] >= a[0] ? 1 : 0;
        if (fn.equals("smoothstep")) {
            double x = a[2], lo = a[0], hi = a[1];
            if (hi <= lo) return x >= hi ? 1 : 0;
            double u = (x - lo) / (hi - lo);
            if (u < 0) u = 0; if (u > 1) u = 1;
            return u * u * (3 - 2 * u);
        }
        if (fn.equals("sign")) return a[0] > 0 ? 1 : (a[0] < 0 ? -1 : 0);
        if (fn.equals("mod")) return (n > 1 && a[1] != 0) ? ((a[0] % a[1]) + a[1]) % a[1] : 0;
        if (fn.equals("rand")) {
            /* 确定性伪随机：同一 (seed, 参数) 永远同一个结果 —— 动画不能每帧乱跳 */
            long x = e.seed ^ (long) (a[0] * 2654435761L);
            x ^= (x << 13); x ^= (x >>> 7); x ^= (x << 17);
            return ((x >>> 11) & 0xFFFFF) / 1048575.0;
        }
        if (fn.equals("noise")) {
            double x = a[0];
            double i0 = Math.floor(x), f = x - i0;
            long h = (long) i0;
            h ^= (h << 13); h ^= (h >>> 7); h ^= (h << 17);
            double r0 = ((h >>> 11) & 0xFFFFF) / 1048575.0;
            h = (long) (i0 + 1);
            h ^= (h << 13); h ^= (h >>> 7); h ^= (h << 17);
            double r1 = ((h >>> 11) & 0xFFFFF) / 1048575.0;
            double u = f * f * (3 - 2 * f);
            return r0 + (r1 - r0) * u;
        }
        return 0;
    }

    /** 语句块（编译产物）。外部只用 {@link #compile}/{@link #run} 两个入口，类型本身只需可见。 */
    public static abstract class Stmt {
        abstract void run(Env e);
    }

    private static final class Assign extends Stmt {
        final String name;
        final char op;      /* 0 = 直接赋值；否则 += -= *= /= */
        final Node v;
        Assign(String n, char op, Node v) { name = n; this.op = op; this.v = v; }
        void run(Env e) {
            double x = v.eval(e);
            if (op == 0) { e.set(name, x); return; }
            double old = e.get(name);
            switch (op) {
                case '+': e.set(name, old + x); break;
                case '-': e.set(name, old - x); break;
                case '*': e.set(name, old * x); break;
                case '/': e.set(name, x == 0 ? 0 : old / x); break;
            }
        }
    }

    private static final class IncDec extends Stmt {
        final String name;
        final int delta;
        IncDec(String n, int d) { name = n; delta = d; }
        void run(Env e) { e.set(name, e.get(name) + delta); }
    }

    private static final class ExprStmt extends Stmt {
        final Node n;
        ExprStmt(Node n) { this.n = n; }
        void run(Env e) { n.eval(e); }
    }

    private static final class If extends Stmt {
        final Node c;
        final Stmt a, b;
        If(Node c, Stmt a, Stmt b) { this.c = c; this.a = a; this.b = b; }
        void run(Env e) {
            if (!e.tick()) throw new Stop();
            if (c.eval(e) != 0) { if (a != null) a.run(e); }
            else if (b != null) b.run(e);
        }
    }

    private static final class Block extends Stmt {
        final ArrayList<Stmt> list;
        Block(ArrayList<Stmt> l) { list = l; }
        void run(Env e) { for (int i = 0; i < list.size(); i++) list.get(i).run(e); }
    }

    private static final class While extends Stmt {
        final Node c;
        final Stmt body;
        While(Node c, Stmt b) { this.c = c; body = b; }
        void run(Env e) {
            while (e.tick() && c.eval(e) != 0) {
                if (body != null) body.run(e);
            }
        }
    }

    private static final class For extends Stmt {
        final Stmt init;
        final Node cond;
        final Stmt step;
        final Stmt body;
        For(Stmt i, Node c, Stmt s, Stmt b) { init = i; cond = c; step = s; body = b; }
        void run(Env e) {
            if (init != null) init.run(e);
            while (e.tick() && (cond == null || cond.eval(e) != 0)) {
                if (body != null) body.run(e);
                if (step != null) step.run(e);
            }
        }
    }

    /** 步数/长度超限时抛出，外部 catch 后放弃这一帧。 */
    public static final class Stop extends RuntimeException {
        Stop() { super("expr budget"); }
    }
    /** 语法错误（带位置，给设置页显示）。 */
    public static final class ParseError extends RuntimeException {
        public final int pos;
        ParseError(String msg, int pos) { super(msg + "（位置 " + pos + "）"); this.pos = pos; }
    }

    /* ======================================================== 词法 */
    private static final int T_NUM = 1, T_ID = 2, T_OP = 3, T_END = 4;

    private static final class Tok {
        int t;
        double n;
        String s;
        int pos;
        Tok(int t, double n, String s, int pos) { this.t = t; this.n = n; this.s = s; this.pos = pos; }
        public String toString() { return t == T_NUM ? String.valueOf(n) : String.valueOf(s); }
    }

    private static final String[] OPS = {
            "++", "--", "+=", "-=", "*=", "/=", "==", "!=", "<=", ">=", "&&", "||",
            "+", "-", "*", "/", "%", "^", "(", ")", "<", ">", "=", "!", "?", ":", "}", ",", "&", "|"
    };

    private static ArrayList<Tok> lex(String s) {
        ArrayList<Tok> out = new ArrayList<Tok>();
        int i = 0, n = s.length();
        while (i < n) {
            char c = s.charAt(i);
            if (c == '\n' || c == ';') { out.add(new Tok(T_OP, 0, ";", i)); i++; continue; }
            if (c == ' ' || c == '\t' || c == '\r') { i++; continue; }
            if (c == '#' || (c == '/' && i + 1 < n && s.charAt(i + 1) == '/')) {
                while (i < n && s.charAt(i) != '\n') i++;
                continue;
            }
            if (c == '/' && i + 1 < n && s.charAt(i + 1) == '*') {
                i += 2;
                while (i + 1 < n && !(s.charAt(i) == '*' && s.charAt(i + 1) == '/')) i++;
                i = Math.min(n, i + 2);
                continue;
            }
            if (c >= '0' && c <= '9' || (c == '.' && i + 1 < n && Character.isDigit(s.charAt(i + 1)))) {
                int st = i;
                while (i < n && (Character.isDigit(s.charAt(i)) || s.charAt(i) == '.')) i++;
                if (i < n && (s.charAt(i) == 'e' || s.charAt(i) == 'E')) {
                    i++;
                    if (i < n && (s.charAt(i) == '+' || s.charAt(i) == '-')) i++;
                    while (i < n && Character.isDigit(s.charAt(i))) i++;
                }
                double v;
                try { v = Double.parseDouble(s.substring(st, i)); } catch (Throwable t) { v = 0; }
                out.add(new Tok(T_NUM, v, null, st));
                continue;
            }
            if (Character.isLetter(c) || c == '_') {
                int st = i;
                while (i < n && (Character.isLetterOrDigit(s.charAt(i)) || s.charAt(i) == '_')) i++;
                out.add(new Tok(T_ID, 0, s.substring(st, i), st));
                continue;
            }
            boolean hit = false;
            for (int k = 0; k < OPS.length; k++) {
                String o = OPS[k];
                if (s.startsWith(o, i)) { out.add(new Tok(T_OP, 0, o, i)); i += o.length(); hit = true; break; }
            }
            if (hit) continue;
            throw new ParseError("不认识的字符 '" + c + "'", i);
        }
        out.add(new Tok(T_END, 0, "", n));
        return out;
    }

    /* ======================================================== 语法 */
    private final ArrayList<Tok> toks;
    private int p;
    private int depth;

    private Expr(ArrayList<Tok> t) { toks = t; }

    private Tok peek() { return toks.get(p); }
    private Tok next() { return toks.get(p++); }
    private boolean isOp(String s) { Tok t = peek(); return t.t == T_OP && s.equals(t.s); }
    private boolean isId(String s) { Tok t = peek(); return t.t == T_ID && s.equals(t.s); }

    private void expect(String op) {
        if (!isOp(op)) throw new ParseError("这里应该是 '" + op + "'，实际是 '" + peek() + "'", peek().pos);
        p++;
    }

    private void skipSemis() {
        while (isOp(";")) p++;
    }

    /** 编译一份表达式；抛 {@link ParseError} 表示语法错。 */
    public static Stmt compile(String src) {
        if (src == null) return null;
        String s = src.trim();
        if (s.length() == 0) return null;
        if (s.length() > MAX_LEN) throw new ParseError("表达式太长（上限 " + MAX_LEN + " 字符）", 0);
        Expr ex = new Expr(lex(s));
        ArrayList<Stmt> list = new ArrayList<Stmt>();
        ex.skipSemis();
        while (ex.peek().t != T_END) {
            list.add(ex.statement());
            ex.skipSemis();
        }
        return list.isEmpty() ? null : new Block(list);
    }

    private Stmt statement() {
        if (++depth > 32) throw new ParseError("嵌套太深", peek().pos);
        try {
            Tok t = peek();
            if (t.t == T_ID) {
                String id = t.s;
                if (id.equals("if")) return ifStmt();
                if (id.equals("for")) return forStmt();
                if (id.equals("while")) return whileStmt();
                if (id.equals("let") || id.equals("var") || id.equals("int") || id.equals("double")
                        || id.equals("float") || id.equals("long") || id.equals("bool")
                        || id.equals("const") || id.equals("auto")) {
                    p++;
                    if (peek().t != T_ID) throw new ParseError("类型关键字后面要跟变量名", peek().pos);
                }
            }
            if (isOp("{")) return block();
            /* 赋值 / ++ / -- / 表达式 */
            if (peek().t == T_ID) {
                String name = peek().s;
                Tok n1 = toks.get(p + 1);
                if (n1.t == T_OP) {
                    if (n1.s.equals("=") ) {
                        p += 2;
                        return new Assign(name, (char) 0, expr());
                    }
                    if (n1.s.length() == 2 && n1.s.charAt(1) == '='
                            && "+-*/".indexOf(n1.s.charAt(0)) >= 0) {
                        p += 2;
                        return new Assign(name, n1.s.charAt(0), expr());
                    }
                    if (n1.s.equals("++")) { p += 2; return new IncDec(name, 1); }
                    if (n1.s.equals("--")) { p += 2; return new IncDec(name, -1); }
                }
            }
            return new ExprStmt(expr());
        } finally {
            depth--;
        }
    }

    private Stmt block() {
        expect("{");
        ArrayList<Stmt> list = new ArrayList<Stmt>();
        skipSemis();
        while (!isOp("}")) {
            if (peek().t == T_END) throw new ParseError("少了 '}'", peek().pos);
            list.add(statement());
            skipSemis();
        }
        expect("}");
        return new Block(list);
    }

    private Stmt ifStmt() {
        p++;   /* if */
        boolean paren = isOp("(");
        if (paren) p++;
        Node c = expr();
        if (paren) expect(")");
        Stmt a = statement();
        skipSemis();
        Stmt b = null;
        if (isId("else") || isId("elif")) { p++; b = statement(); }
        return new If(c, a, b);
    }

    private Stmt whileStmt() {
        p++;
        boolean paren = isOp("(");
        if (paren) p++;
        Node c = expr();
        if (paren) expect(")");
        return new While(c, statement());
    }

    private Stmt forStmt() {
        p++;   /* for */
        expect("(");
        /* for (i = 0; i < 4; i++) */
        Stmt init = null, step = null;
        Node cond = null;
        if (!isOp(";")) {
            String name = peek().t == T_ID ? peek().s : null;
            Tok n1 = toks.get(p + 1);
            if (name != null && n1.t == T_OP && n1.s.equals("=")) {
                p += 2;
                init = new Assign(name, (char) 0, expr());
            } else {
                init = new ExprStmt(expr());
            }
        }
        expect(";");
        if (!isOp(";")) cond = expr();
        expect(";");
        if (!isOp(")")) {
            if (peek().t == T_ID) {
                String name = peek().s;
                Tok n1 = toks.get(p + 1);
                if (n1.t == T_OP) {
                    if (n1.s.equals("=")) { p += 2; step = new Assign(name, (char) 0, expr()); }
                    else if (n1.s.equals("++")) { p += 2; step = new IncDec(name, 1); }
                    else if (n1.s.equals("--")) { p += 2; step = new IncDec(name, -1); }
                    else if (n1.s.length() == 2 && n1.s.charAt(1) == '='
                            && "+-*/".indexOf(n1.s.charAt(0)) >= 0) {
                        p += 2;
                        step = new Assign(name, n1.s.charAt(0), expr());
                    }
                }
            }
            if (step == null) step = new ExprStmt(expr());
        }
        expect(")");
        return new For(init, cond, step, statement());
    }

    private Node expr() { return assign(); }

    private Node assign() {
        Node l = ternary();
        return l;
    }

    private Node ternary() {
        Node c = orExpr();
        if (isOp("?")) {
            p++;
            Node a = ternary();
            expect(":");
            Node b = ternary();
            return new Ter(c, a, b);
        }
        /* Python:  a if cond else b  →  (cond ? a : b) */
        if (isId("if")) {
            p++;
            Node cond = orExpr();
            Node a = c;
            Node b = new Num(0);
            if (isId("else")) { p++; b = ternary(); }
            return new Ter(cond, a, b);
        }
        return c;
    }

    private Node orExpr() {
        Node l = andExpr();
        while (isOp("||") || isId("or")) { p++; l = new Bin('|', l, andExpr()); }
        return l;
    }

    private Node andExpr() {
        Node l = eqExpr();
        while (isOp("&&") || isId("and")) { p++; l = new Bin('&', l, eqExpr()); }
        return l;
    }

    private Node eqExpr() {
        Node l = relExpr();
        while (isOp("==") || isOp("!=")) {
            char op = isOp("==") ? '=' : '!';
            p++;
            l = new Bin(op, l, relExpr());
        }
        return l;
    }

    private Node relExpr() {
        Node l = addExpr();
        while (isOp("<") || isOp(">") || isOp("<=") || isOp(">=")) {
            String s = next().s;
            char op = s.equals("<") ? '<' : s.equals(">") ? '>' : s.equals("<=") ? 'l' : 'g';
            l = new Bin(op, l, addExpr());
        }
        return l;
    }

    private Node addExpr() {
        Node l = mulExpr();
        while (isOp("+") || isOp("-")) {
            char op = next().s.charAt(0);
            l = new Bin(op, l, mulExpr());
        }
        return l;
    }

    private Node mulExpr() {
        Node l = powExpr();
        while (isOp("*") || isOp("/") || isOp("%")) {
            char op = next().s.charAt(0);
            l = new Bin(op, l, powExpr());
        }
        return l;
    }

    private Node powExpr() {
        Node l = unary();
        while (isOp("^")) { p++; l = new Bin('^', l, unary()); }
        return l;
    }

    private Node unary() {
        if (isOp("-")) { p++; return new Un('-', unary()); }
        if (isOp("+")) { p++; return unary(); }
        if (isOp("!")) { p++; return new Un('!', unary()); }
        if (isId("not")) { p++; return new Un('!', unary()); }
        return primary();
    }

    private Node primary() {
        Tok t = peek();
        if (t.t == T_NUM) { p++; return new Num(t.n); }
        if (isOp("(")) { p++; Node n = expr(); expect(")"); return n; }
        if (t.t == T_ID) {
            String id = t.s;
            if (id.equals("true") || id.equals("True")) { p++; return new Num(1); }
            if (id.equals("false") || id.equals("False")) { p++; return new Num(0); }
            if (id.equals("pi") || id.equals("PI")) { p++; return new Num(Math.PI); }
            if (id.equals("tau") || id.equals("TAU")) { p++; return new Num(Math.PI * 2); }
            if (id.equals("e") || id.equals("E")) { p++; return new Num(Math.E); }
            p++;
            if (isOp("(")) {
                p++;
                ArrayList<Node> args = new ArrayList<Node>();
                if (!isOp(")")) {
                    args.add(expr());
                    while (isOp(",")) { p++; args.add(expr()); }
                }
                expect(")");
                return new Call(id, args.toArray(new Node[args.size()]));
            }
            return new Var(id);
        }
        throw new ParseError("这里缺一个值，实际是 '" + t + "'", t.pos);
    }

    /* ======================================================== 求值入口 */

    /**
     * 跑一遍表达式。异常一律吞掉（动画不能因为用户写错一个字符就停）：
     * 出错时返回 null，调用方用"上一次的结果"或回落到拍位映射。
     */
    public static boolean run(Stmt prog, Env env) {
        if (prog == null) return false;
        env.steps = 0;
        try {
            prog.run(env);
            return true;
        } catch (Stop s) {
            return false;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 只编译不跑（设置页「检查」按钮用）。返回 null = 没问题，否则是错误文本。 */
    public static String check(String src) {
        try {
            compile(src);
            return null;
        } catch (ParseError pe) {
            return pe.getMessage();
        } catch (Throwable t) {
            return String.valueOf(t.getMessage());
        }
    }
}
