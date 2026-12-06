# 03 — Load-Time Bytecode Verifier Specification

Because GVM has **no garbage collector**, memory safety cannot rely on runtime tracing to keep objects alive. Instead, GVM performs **modular, per-function abstract interpretation** at module load time (analogous to the JVM bytecode verifier, extended with Goose region lifetimes).

If `verify_module(module)` succeeds, execution is guaranteed free of:
* Use-after-free / dangling references across `RESET` or `RET`
* Stack-tip corruption (overlapping allocations inside an open `vec<T>`)
* Operand stack underflow or type confusion
* Unbalanced `MARK` / `RESET` leaks

---

## 1. Abstract Domain

At every reachable program counter `pc`, the verifier computes an abstract `FrameState`:

```text
AbstractVal = (vtype: ValueType, mark_depth: int)

FrameState = {
    stack       : tuple[AbstractVal, ...]
    locals      : tuple[Optional[AbstractVal], ...]
    mark_depths : tuple[int, ...]                  # length = fn.num_regions
    open_vecs   : tuple[Optional[(elem_kind, sidx)], ...]  # length = fn.num_regions
}
```

### Meaning of `mark_depth`
* `mark_depth = 0`: The reference lives in a **caller-owned region** (parameter or `r_out`) or the `'static` segment (`region = -1`). It remains valid for the entire duration of the current function call and may safely be returned.
* `mark_depth = d > 0`: The reference was created on region `r` while `mark_depths[r] == d`. It becomes **invalid** the moment a `RESET r` lowers `mark_depths[r]` below `d`.

---

## 2. Worklist Dataflow & Join-Point Rules

Verification starts at `pc = 0` with:
* `stack = ()`
* `locals[0..n_params-1]` initialized to `AbstractVal(param_types[i], mark_depth=0)`; remaining locals `None`
* `mark_depths = (0, ..., 0)`
* `open_vecs = (None, ..., None)`

When two control-flow paths merge at `target_pc` with states $A$ and $B$:
1. `A.mark_depths == B.mark_depths` (MUST match exactly—no conditionally leaked marks).
2. `A.open_vecs == B.open_vecs` (MUST match exactly—no conditionally open vectors).
3. `len(A.stack) == len(B.stack)` and every slot's type must match (or merge `'static` string with `ref<r, str>` to `ref<r, str>`), taking `max(A.mark_depth, B.mark_depth)` (the conservatively shorter lifetime).
4. For each local slot `i`: if either path is `None` or types disagree, the merged local becomes `None` (uninitialized/unreadable); otherwise take `max(A.mark_depth, B.mark_depth)`.

---

## 3. Formal Safety Invariants

### Invariant 1 — Structured `MARK` / `RESET` Discipline
* `MARK r`: requires `open_vecs[r] is None`. Increments `mark_depths[r] += 1`.
* `RESET r`: requires `mark_depths[r] > 0` and `open_vecs[r] is None`. Decrements `mark_depths[r] -= 1`.
* On `RESET r` (yielding `new_depth = mark_depths[r]`):
  * **Operand stack check:** If *any* value on `stack` is a `ref<r, _>` with `mark_depth > new_depth`, **REJECT** immediately (`RESET invalidates live reference on operand stack`).
  * **Local invalidation:** Any local slot holding `ref<r, _>` with `mark_depth > new_depth` is overwritten with `None`. Any subsequent `LOAD_LOCAL` of that slot is **REJECTED** (`load of invalidated post-RESET local`).
* At `RET` / `RET_VOID`: **ALL** `mark_depths` MUST be `0` and **ALL** `open_vecs` MUST be `None`.

### Invariant 2 — No Dangling Return References
At `RET`, for every returned value `v` matching `fn.return_types[i]`:
* If `v.vtype.is_ref()` and `v.vtype.region >= 0`, then `v.mark_depth` MUST equal `0`.
* Static string literals (`region == -1`) always have `mark_depth == 0` and satisfy any `ref<r, str>` return type.

### Invariant 3 — Outlives Rule (`SET_FIELD`)
When storing a reference `val` into a struct `ref`:
* If `val.vtype.is_ref()` and `val.vtype.region >= 0`: require `val.mark_depth <= ref.mark_depth`.
* A reference created inside an inner `MARK` scope cannot be written into a struct allocated in an outer scope.

### Invariant 4 — Stack-Tip Exclusivity
While `open_vecs[r] is not None`:
* No `VEC_OPEN_* r`, `VEC_RESUME_* r`, `ALLOC_STRUCT r`, `MAP_NEW r`, `STR_CONCAT r`, `UNION_PACK r`, `MARK r`, or `RESET r` may execute on `r`.
* `VEC_RESUME_* r` requires `open_vecs[r] is None` and a matching `ref<r, vec<T>>` on top of the operand stack; it marks `open_vecs[r]` active until a matching `VEC_CLOSE r`.
* Only `VEC_PUSH_* r` / `VEC_EMPLACE_STRUCT r` (matching the open vec's element type) and `VEC_CLOSE r` may mutate `r`'s bump pointer. `VEC_EMPLACE_STRUCT r, sidx` pushes `ref<r, sidx>` at `mark_depth = marks[r]` for direct in-place field initialization.
* Read/in-place-write operations (`VEC_LEN`, `VEC_GET_*`, `VEC_SET_*`, `VEC_GET_ELEM_REF`, `GET_FIELD`, `SET_FIELD`) **are allowed** on `r` because `r`'s base address never moves and `len` is updated on every push.

### Invariant 5 — Sub-Object Lifetime Inheritance
* `VEC_GET_ELEM_REF` on `ref<r, vec<S>>` produces `ref<r, S>` with the **exact same `region` and `mark_depth`** as the vector.
* `GET_SUBSTRUCT_REF` on `ref<r, Parent>` produces `ref<r, Child>` with the **exact same `region` and `mark_depth`** as the parent.
* `UNION_UNPACK` on `ref<r, Union>` produces `ref<r, Impl>` with the **exact same `region` and `mark_depth`** as the union.

### Invariant 6 — Call-Site Region Aliasing (`INVOKE`)
For `INVOKE callee [r_0, ..., r_{m-1}]`:
1. Compute `callee_mut_regions`: the set of callee regions that appear as the target of any allocating/marking opcode (`MARK`, `RESET`, `ALLOC_STRUCT`, `VEC_OPEN_*`, `VEC_RESUME_*`, `STR_CONCAT`, `MAP_NEW`, `UNION_PACK`) inside `callee`.
2. For every callee region `c_r` mapped to caller region `cr = region_map[c_r]`:
   * If `open_vecs[cr] is not None` and `c_r ∈ callee_mut_regions`, **REJECT**.
   * Conversely, if `c_r ∉ callee_mut_regions` (e.g., `callee` only reads/mutates existing elements of an open arena like `rotateLeft(nodes, ...)`), passing `cr` is **proven safe**!
3. Every returned `ref<c_r, T>` is remapped to caller region `out_r = region_map[c_r]` with `mark_depth = marks[out_r]`.

---

## 4. Examples of Rejected Bytecode

### Example A: Returning a Dangling Reference
```text
fn BadReturn<r0>() -> ref<r0, Item>:
  0000: MARK r0
  0001: ALLOC_STRUCT r0, Item   // stack: [ref<r0, Item> @ mark_depth=1]
  0002: RESET r0                // REJECTED: invalidates live ref on operand stack
  0003: RET
```

### Example B: Leaking a `MARK`
```text
fn LeakMark<r0>() -> void:
  0000: MARK r0
  0001: RET_VOID                // REJECTED: RET_VOID with unclosed MARKs: [1]
```

### Example C: Corrupting an Open Vector Tip
```text
fn CorruptTip<r0>() -> void:
  0000: VEC_OPEN_I64 r0
  0001: ALLOC_STRUCT r0, Item   // REJECTED: cannot ALLOC_STRUCT on r0 while vec is open
  0002: VEC_CLOSE r0
  0003: RET_VOID
```
