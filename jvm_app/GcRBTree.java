/**
 * Identical Red-Black Tree algorithm written in standard GC Java (heap-allocated Node objects)
 * for apples-to-apples benchmarking against the zero-GC RBTree.jless compiled class.
 */
public final class GcRBTree {
    static final class Node {
        long key;
        long val;
        int color; // 0 = BLACK, 1 = RED
        Node left;
        Node right;
        Node parent;

        Node(long key, long val, int color) {
            this.key = key;
            this.val = val;
            this.color = color;
        }
    }

    private static boolean isRed(Node n) {
        return n != null && n.color == 1;
    }

    private static Node rotateLeft(Node root, Node x) {
        Node y = x.right;
        x.right = y.left;
        if (y.left != null) {
            y.left.parent = x;
        }
        y.parent = x.parent;
        if (x.parent == null) {
            root = y;
        } else if (x == x.parent.left) {
            x.parent.left = y;
        } else {
            x.parent.right = y;
        }
        y.left = x;
        x.parent = y;
        return root;
    }

    private static Node rotateRight(Node root, Node y) {
        Node x = y.left;
        y.left = x.right;
        if (x.right != null) {
            x.right.parent = y;
        }
        x.parent = y.parent;
        if (y.parent == null) {
            root = x;
        } else if (y == y.parent.right) {
            y.parent.right = x;
        } else {
            y.parent.left = x;
        }
        x.right = y;
        y.parent = x;
        return root;
    }

    private static Node fixInsert(Node root, Node z) {
        while (z.parent != null && z.parent.color == 1) {
            Node p = z.parent;
            Node gp = p.parent;
            if (gp == null) {
                break;
            }
            if (p == gp.left) {
                Node uncle = gp.right;
                if (isRed(uncle)) {
                    p.color = 0;
                    uncle.color = 0;
                    gp.color = 1;
                    z = gp;
                } else {
                    if (z == p.right) {
                        z = p;
                        root = rotateLeft(root, z);
                        p = z.parent;
                        gp = p.parent;
                    }
                    p.color = 0;
                    gp.color = 1;
                    root = rotateRight(root, gp);
                }
            } else {
                Node uncle = gp.left;
                if (isRed(uncle)) {
                    p.color = 0;
                    uncle.color = 0;
                    gp.color = 1;
                    z = gp;
                } else {
                    if (z == p.left) {
                        z = p;
                        root = rotateRight(root, z);
                        p = z.parent;
                        gp = p.parent;
                    }
                    p.color = 0;
                    gp.color = 1;
                    root = rotateLeft(root, gp);
                }
            }
        }
        root.color = 0;
        return root;
    }

    private static Node insert(Node root, long key, long val) {
        Node z = new Node(key, val, 1);
        Node y = null;
        Node x = root;
        while (x != null) {
            y = x;
            if (key < x.key) {
                x = x.left;
            } else if (key > x.key) {
                x = x.right;
            } else {
                x.val = val;
                return root;
            }
        }
        z.parent = y;
        if (y == null) {
            root = z;
        } else if (key < y.key) {
            y.left = z;
        } else {
            y.right = z;
        }
        return fixInsert(root, z);
    }

    private static long searchVal(Node root, long key) {
        Node cur = root;
        while (cur != null) {
            long ck = cur.key;
            if (key == ck) {
                return cur.val;
            }
            cur = key < ck ? cur.left : cur.right;
        }
        return -1;
    }

    private static long verifyRB(Node n, long minKey, long maxKey) {
        if (n == null) {
            return 1;
        }
        if (n.key <= minKey || n.key >= maxKey) {
            return -1;
        }
        if (n.color == 1 && (isRed(n.left) || isRed(n.right))) {
            return -1;
        }
        long lbh = verifyRB(n.left, minKey, n.key);
        if (lbh < 0) return -1;
        long rbh = verifyRB(n.right, n.key, maxKey);
        if (rbh < 0 || lbh != rbh) return -1;
        return n.color == 0 ? lbh + 1 : lbh;
    }

    private static long countNodes(Node n) {
        if (n == null) return 0;
        return 1 + countNodes(n.left) + countNodes(n.right);
    }

    public static boolean verifyTree(long n) {
        Node root = null;
        for (long i = 0; i < n; i++) {
            long k = (i * 2654435761L) % 1000000007L;
            root = insert(root, k, k * 3L + 7L);
        }
        return root != null && root.color == 0
                && verifyRB(root, -1, 1000000008L) > 0
                && countNodes(root) == n;
    }

    public static long benchmarkInsertAndLookup(long n, long lookups) {
        Node root = null;
        for (long i = 0; i < n; i++) {
            long k = (i * 2654435761L) % 1000000007L;
            root = insert(root, k, k * 3L + 7L);
        }
        long checksum = 0;
        for (long j = 0; j < lookups; j++) {
            long q = (j * 2654435761L) % 1000000007L;
            long v = searchVal(root, q);
            if (v >= 0) {
                checksum += v;
            }
        }
        return checksum;
    }
}
