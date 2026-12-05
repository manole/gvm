import java.util.ArrayList;

public class Demo {
    static class Node {
        long val;
        long next;

        Node(long val, long next) {
            this.val = val;
            this.next = next;
        }
    }

    static ArrayList<Long> filterPositive(ArrayList<Long> nums) {
        ArrayList<Long> out = new ArrayList<>();
        for (long i = 0; i < nums.size(); i++) {
            if (nums.get(i) > 0) {
                out.add(nums.get(i));
            }
        }
        return out;
    }

    static long sumLinkedArena(ArrayList<Node> nodes, long head) {
        long sum = 0;
        long cur = head;
        while (cur >= 0) {
            sum += nodes.get(cur).val;
            cur = nodes.get(cur).next;
        }
        return sum;
    }

    public static void main(String[] args) {
        // 1. Build an ArrayList and filter it across method boundaries (caller-owned r_out)
        ArrayList<Long> input = new ArrayList<>();
        input.add(-5);
        input.add(10);
        input.add(-2);
        input.add(25);
        input.add(7);

        ArrayList<Long> pos = filterPositive(input);
        System.out.println(pos);

        // 2. Zero-GC linked list using long indices into a flat inline ArrayList<Node> arena
        ArrayList<Node> arena = new ArrayList<>();
        arena.add(new Node(100, 1));
        arena.add(new Node(200, 2));
        arena.add(new Node(300, -1));
        System.out.println(sumLinkedArena(arena, 0));
    }
}
