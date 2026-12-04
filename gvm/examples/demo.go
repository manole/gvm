package main

type Node struct {
    Val  int64
    Next int64
}

func FilterPositive(nums []int64) []int64 {
    var out []int64
    for i := 0; i < len(nums); i++ {
        if nums[i] > 0 {
            out = append(out, nums[i])
        }
    }
    return out
}

func SumLinkedArena(nodes []Node, head int64) int64 {
    sum := 0
    cur := head
    for cur >= 0 {
        sum += nodes[cur].Val
        cur = nodes[cur].Next
    }
    return sum
}

func main() {
    // 1. Build a slice and filter it across function boundaries (caller-owned r_out)
    var input []int64
    input = append(input, -5)
    input = append(input, 10)
    input = append(input, -2)
    input = append(input, 25)
    input = append(input, 7)

    pos := FilterPositive(input)
    println(pos)

    // 2. Zero-GC linked list using integer indices into a flat inline []Node arena
    var arena []Node
    arena = append(arena, Node{Val: 100, Next: 1})
    arena = append(arena, Node{Val: 200, Next: 2})
    arena = append(arena, Node{Val: 300, Next: -1})
    println(SumLinkedArena(arena, 0))
}
