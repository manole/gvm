package main

// Zero-GC Red-Black Tree on GVM.
// All nodes live inline in a single contiguous []RBNode Data Stack arena
// using int64 indices (-1 = NIL, Color: 0 = BLACK, 1 = RED).
// Zero heap allocations, zero internal pointers, O(1) RESET teardown.

type RBNode struct {
    Key    int64
    Val    int64
    Color  int64
    Left   int64
    Right  int64
    Parent int64
}

func IsRed(nodes []RBNode, idx int64) bool {
    if idx < 0 {
        return false
    }
    return nodes[idx].Color == 1
}

func RotateLeft(nodes []RBNode, root int64, x int64) int64 {
    y := nodes[x].Right
    nodes[x].Right = nodes[y].Left
    if nodes[y].Left >= 0 {
        nodes[nodes[y].Left].Parent = x
    }
    nodes[y].Parent = nodes[x].Parent
    if nodes[x].Parent < 0 {
        root = y
    } else if x == nodes[nodes[x].Parent].Left {
        nodes[nodes[x].Parent].Left = y
    } else {
        nodes[nodes[x].Parent].Right = y
    }
    nodes[y].Left = x
    nodes[x].Parent = y
    return root
}

func RotateRight(nodes []RBNode, root int64, y int64) int64 {
    x := nodes[y].Left
    nodes[y].Left = nodes[x].Right
    if nodes[x].Right >= 0 {
        nodes[nodes[x].Right].Parent = y
    }
    nodes[x].Parent = nodes[y].Parent
    if nodes[y].Parent < 0 {
        root = x
    } else if y == nodes[nodes[y].Parent].Right {
        nodes[nodes[y].Parent].Right = x
    } else {
        nodes[nodes[y].Parent].Left = x
    }
    nodes[x].Right = y
    nodes[y].Parent = x
    return root
}

func FixInsert(nodes []RBNode, root int64, z int64) int64 {
    for nodes[z].Parent >= 0 && nodes[nodes[z].Parent].Color == 1 {
        p := nodes[z].Parent
        gp := nodes[p].Parent
        if gp < 0 {
            break
        }
        if p == nodes[gp].Left {
            uncle := nodes[gp].Right
            if IsRed(nodes, uncle) {
                // Case 1: Red uncle -> recolor
                nodes[p].Color = 0
                nodes[uncle].Color = 0
                nodes[gp].Color = 1
                z = gp
            } else {
                if z == nodes[p].Right {
                    // Case 2: Triangle -> rotate left on parent
                    z = p
                    root = RotateLeft(nodes, root, z)
                    p = nodes[z].Parent
                    gp = nodes[p].Parent
                }
                // Case 3: Line -> recolor + rotate right on grandparent
                nodes[p].Color = 0
                nodes[gp].Color = 1
                root = RotateRight(nodes, root, gp)
            }
        } else {
            uncle := nodes[gp].Left
            if IsRed(nodes, uncle) {
                // Mirror Case 1
                nodes[p].Color = 0
                nodes[uncle].Color = 0
                nodes[gp].Color = 1
                z = gp
            } else {
                if z == nodes[p].Left {
                    // Mirror Case 2
                    z = p
                    root = RotateRight(nodes, root, z)
                    p = nodes[z].Parent
                    gp = nodes[p].Parent
                }
                // Mirror Case 3
                nodes[p].Color = 0
                nodes[gp].Color = 1
                root = RotateLeft(nodes, root, gp)
            }
        }
    }
    nodes[root].Color = 0
    return root
}

func LinkAndFix(nodes []RBNode, root int64, z int64) int64 {
    key := nodes[z].Key
    y := -1
    x := root
    for x >= 0 {
        y = x
        if key < nodes[x].Key {
            x = nodes[x].Left
        } else if key > nodes[x].Key {
            x = nodes[x].Right
        } else {
            // Update existing key in place
            nodes[x].Val = nodes[z].Val
            return root
        }
    }
    nodes[z].Parent = y
    if y < 0 {
        root = z
    } else if key < nodes[y].Key {
        nodes[y].Left = z
    } else {
        nodes[y].Right = z
    }
    return FixInsert(nodes, root, z)
}

func Search(nodes []RBNode, root int64, key int64) (int64, bool) {
    cur := root
    for cur >= 0 {
        if key == nodes[cur].Key {
            return nodes[cur].Val, true
        }
        if key < nodes[cur].Key {
            cur = nodes[cur].Left
        } else {
            cur = nodes[cur].Right
        }
    }
    return 0, false
}

// VerifyRB checks BST ordering, no red-red violation, and uniform black-height.
func VerifyRB(nodes []RBNode, idx int64, minKey int64, maxKey int64) (int64, bool) {
    if idx < 0 {
        return 1, true
    }
    k := nodes[idx].Key
    if k <= minKey || k >= maxKey {
        return 0, false
    }
    l := nodes[idx].Left
    r := nodes[idx].Right
    if nodes[idx].Color == 1 {
        if IsRed(nodes, l) || IsRed(nodes, r) {
            return 0, false
        }
    }
    lbh, lok := VerifyRB(nodes, l, minKey, k)
    if !lok {
        return 0, false
    }
    rbh, rok := VerifyRB(nodes, r, k, maxKey)
    if !rok || lbh != rbh {
        return 0, false
    }
    if nodes[idx].Color == 0 {
        return lbh + 1, true
    }
    return lbh, true
}

func CountNodes(nodes []RBNode, idx int64) int64 {
    if idx < 0 {
        return 0
    }
    return 1 + CountNodes(nodes, nodes[idx].Left) + CountNodes(nodes, nodes[idx].Right)
}

func main() {
    var nodes []RBNode
    root := -1

    // Insert 50 keys using a scrambled sequence (key = (i*17 + 13) % 50)
    // to force heavy left/right rotations and recoloring.
    for i := 0; i < 50; i++ {
        k := (i*17 + 13) % 50
        idx := len(nodes)
        nodes = append(nodes, RBNode{
            Key:    k,
            Val:    k * 100,
            Color:  1,
            Left:   -1,
            Right:  -1,
            Parent: -1,
        })
        root = LinkAndFix(nodes, root, idx)
    }

    // Verify all Red-Black Tree invariants
    rootIsBlack := nodes[root].Color == 0
    bh, valid := VerifyRB(nodes, root, -1000000, 1000000)
    count := CountNodes(nodes, root)

    println("RB-Tree valid:")
    println(rootIsBlack && valid)
    println("Node count:")
    println(count)
    println("Black height:")
    println(bh)

    // Verify lookups (hits and misses)
    v25, ok25 := Search(nodes, root, 25)
    v99, ok99 := Search(nodes, root, 99)
    println("Search(25):")
    println(v25)
    println(ok25)
    println("Search(99):")
    println(v99)
    println(ok99)
}
