import java.util.ArrayList;

// Zero-GC Red-Black Tree on GVM.
// All nodes live inline in a single contiguous ArrayList<RBNode> Data Stack arena
// using long indices (-1 = NIL, color: 0 = BLACK, 1 = RED).
// Zero heap allocations, zero internal pointers, O(1) RESET teardown.

public class RBTree {
    static class RBNode {
        long key;
        long val;
        long color;
        long left;
        long right;
        long parent;

        RBNode(long key, long val, long color, long left, long right, long parent) {
            this.key = key;
            this.val = val;
            this.color = color;
            this.left = left;
            this.right = right;
            this.parent = parent;
        }
    }

    record SearchResult(long val, boolean found) {}

    record VerifyResult(long blackHeight, boolean valid) {}

    static boolean isRed(ArrayList<RBNode> nodes, long idx) {
        if (idx < 0) {
            return false;
        }
        return nodes.get(idx).color == 1;
    }

    static long rotateLeft(ArrayList<RBNode> nodes, long root, long x) {
        long y = nodes.get(x).right;
        nodes.get(x).right = nodes.get(y).left;
        if (nodes.get(y).left >= 0) {
            nodes.get(nodes.get(y).left).parent = x;
        }
        nodes.get(y).parent = nodes.get(x).parent;
        if (nodes.get(x).parent < 0) {
            root = y;
        } else if (x == nodes.get(nodes.get(x).parent).left) {
            nodes.get(nodes.get(x).parent).left = y;
        } else {
            nodes.get(nodes.get(x).parent).right = y;
        }
        nodes.get(y).left = x;
        nodes.get(x).parent = y;
        return root;
    }

    static long rotateRight(ArrayList<RBNode> nodes, long root, long y) {
        long x = nodes.get(y).left;
        nodes.get(y).left = nodes.get(x).right;
        if (nodes.get(x).right >= 0) {
            nodes.get(nodes.get(x).right).parent = y;
        }
        nodes.get(x).parent = nodes.get(y).parent;
        if (nodes.get(y).parent < 0) {
            root = x;
        } else if (y == nodes.get(nodes.get(y).parent).right) {
            nodes.get(nodes.get(y).parent).right = x;
        } else {
            nodes.get(nodes.get(y).parent).left = x;
        }
        nodes.get(x).right = y;
        nodes.get(y).parent = x;
        return root;
    }

    static long fixInsert(ArrayList<RBNode> nodes, long root, long z) {
        while (nodes.get(z).parent >= 0 && nodes.get(nodes.get(z).parent).color == 1) {
            long p = nodes.get(z).parent;
            long gp = nodes.get(p).parent;
            if (gp < 0) {
                break;
            }
            if (p == nodes.get(gp).left) {
                long uncle = nodes.get(gp).right;
                if (isRed(nodes, uncle)) {
                    // Case 1: Red uncle -> recolor
                    nodes.get(p).color = 0;
                    nodes.get(uncle).color = 0;
                    nodes.get(gp).color = 1;
                    z = gp;
                } else {
                    if (z == nodes.get(p).right) {
                        // Case 2: Triangle -> rotate left on parent
                        z = p;
                        root = rotateLeft(nodes, root, z);
                        p = nodes.get(z).parent;
                        gp = nodes.get(p).parent;
                    }
                    // Case 3: Line -> recolor + rotate right on grandparent
                    nodes.get(p).color = 0;
                    nodes.get(gp).color = 1;
                    root = rotateRight(nodes, root, gp);
                }
            } else {
                long uncle = nodes.get(gp).left;
                if (isRed(nodes, uncle)) {
                    // Mirror Case 1
                    nodes.get(p).color = 0;
                    nodes.get(uncle).color = 0;
                    nodes.get(gp).color = 1;
                    z = gp;
                } else {
                    if (z == nodes.get(p).left) {
                        // Mirror Case 2
                        z = p;
                        root = rotateRight(nodes, root, z);
                        p = nodes.get(z).parent;
                        gp = nodes.get(p).parent;
                    }
                    // Mirror Case 3
                    nodes.get(p).color = 0;
                    nodes.get(gp).color = 1;
                    root = rotateLeft(nodes, root, gp);
                }
            }
        }
        nodes.get(root).color = 0;
        return root;
    }

    static long linkAndFix(ArrayList<RBNode> nodes, long root, long z) {
        long key = nodes.get(z).key;
        long y = -1;
        long x = root;
        while (x >= 0) {
            y = x;
            if (key < nodes.get(x).key) {
                x = nodes.get(x).left;
            } else if (key > nodes.get(x).key) {
                x = nodes.get(x).right;
            } else {
                // Update existing key in place
                nodes.get(x).val = nodes.get(z).val;
                return root;
            }
        }
        nodes.get(z).parent = y;
        if (y < 0) {
            root = z;
        } else if (key < nodes.get(y).key) {
            nodes.get(y).left = z;
        } else {
            nodes.get(y).right = z;
        }
        return fixInsert(nodes, root, z);
    }

    static SearchResult search(ArrayList<RBNode> nodes, long root, long key) {
        long cur = root;
        while (cur >= 0) {
            if (key == nodes.get(cur).key) {
                return new SearchResult(nodes.get(cur).val, true);
            }
            if (key < nodes.get(cur).key) {
                cur = nodes.get(cur).left;
            } else {
                cur = nodes.get(cur).right;
            }
        }
        return new SearchResult(0, false);
    }

    // verifyRB checks BST ordering, no red-red violation, and uniform black-height.
    static VerifyResult verifyRB(ArrayList<RBNode> nodes, long idx, long minKey, long maxKey) {
        if (idx < 0) {
            return new VerifyResult(1, true);
        }
        long k = nodes.get(idx).key;
        if (k <= minKey || k >= maxKey) {
            return new VerifyResult(0, false);
        }
        long l = nodes.get(idx).left;
        long r = nodes.get(idx).right;
        if (nodes.get(idx).color == 1) {
            if (isRed(nodes, l) || isRed(nodes, r)) {
                return new VerifyResult(0, false);
            }
        }
        VerifyResult leftRes = verifyRB(nodes, l, minKey, k);
        if (!leftRes.valid) {
            return new VerifyResult(0, false);
        }
        VerifyResult rightRes = verifyRB(nodes, r, k, maxKey);
        if (!rightRes.valid || leftRes.blackHeight != rightRes.blackHeight) {
            return new VerifyResult(0, false);
        }
        if (nodes.get(idx).color == 0) {
            return new VerifyResult(leftRes.blackHeight + 1, true);
        }
        return new VerifyResult(leftRes.blackHeight, true);
    }

    static long countNodes(ArrayList<RBNode> nodes, long idx) {
        if (idx < 0) {
            return 0;
        }
        return 1 + countNodes(nodes, nodes.get(idx).left) + countNodes(nodes, nodes.get(idx).right);
    }

    public static void main(String[] args) {
        ArrayList<RBNode> nodes = new ArrayList<>();
        long root = -1;

        // Insert 50 keys using a scrambled sequence (key = (i*17 + 13) % 50)
        // to force heavy left/right rotations and recoloring.
        for (long i = 0; i < 50; i++) {
            long k = (i * 17 + 13) % 50;
            long idx = nodes.size();
            nodes.add(new RBNode(k, k * 100, 1, -1, -1, -1));
            root = linkAndFix(nodes, root, idx);
        }

        // Verify all Red-Black Tree invariants
        boolean rootIsBlack = nodes.get(root).color == 0;
        VerifyResult vr = verifyRB(nodes, root, -1000000, 1000000);
        long count = countNodes(nodes, root);

        System.out.println("RB-Tree valid:");
        System.out.println(rootIsBlack && vr.valid);
        System.out.println("Node count:");
        System.out.println(count);
        System.out.println("Black height:");
        System.out.println(vr.blackHeight);

        // Verify lookups (hits and misses)
        SearchResult r25 = search(nodes, root, 25);
        SearchResult r99 = search(nodes, root, 99);
        System.out.println("search(25):");
        System.out.println(r25.val);
        System.out.println(r25.found);
        System.out.println("search(99):");
        System.out.println(r99.val);
        System.out.println(r99.found);
    }
}
