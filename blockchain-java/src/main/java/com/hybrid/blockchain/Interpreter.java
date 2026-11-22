package com.hybrid.blockchain;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Map;
import java.util.Stack;

/**
 * A deterministic, sandboxed, and metered interpreter for IoT smart contracts.
 * Zero access to host OS, reflection, or non-deterministic APIs.
 */
public class Interpreter {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(Interpreter.class);
    private final byte[] bytecode;
    private final Stack<Long> stack;
    private byte[] memory = new byte[16384]; // 16KB sandbox memory
    private int pc = 0; // Program Counter
    private long gasRemaining;
    private final BlockchainContext context;
    private byte[] returnData = null;

    /** [HC-057] maximum operand-stack depth */
    public static final int MAX_STACK = 1024;

    /**
     * [HC-150] Maximum CALL nesting. Every nested CALL runs a child interpreter on the JVM stack,
     * so without a bound a chain of contracts calling each other ends in a StackOverflowError,
     * which no Exception handler around execution catches.
     */
    public static final int MAX_CALL_DEPTH = 64;

    /**
     * [HC-150] Checks {@code [offset, offset + len)} lies inside memory without overflowing:
     * offset + len used to wrap negative in long arithmetic and pass the check, and then
     * {@code new byte[(int) len]} asked for up to 2 GiB (OutOfMemoryError).
     */
    private void checkRange(long offset, long len) throws Exception {
        if (!safetyRules()) {   // legacy rule (pre-activation replay)
            if (offset < 0 || offset + len > memory.length) throw new Exception("Memory access out of bounds");
            return;
        }
        if (offset < 0 || len < 0 || len > memory.length || offset > memory.length - len)
            throw new Exception("Memory access out of bounds");
    }

    /** [HC-149, HC-150] whether the VM safety rules apply at this block height. */
    /** [HC-151] */
    private boolean v2Rules() {
        return context == null || context.blockHeight >= Config.VM_V2_ACTIVATION_HEIGHT;
    }

    /** [HC-151] RETURN/REVERT copy cost: 3 gas per 32-byte word. */
    private void chargeCopy(long len) throws Exception {
        if (v2Rules() && len > 0) deductGas(3 * ((len + 31) / 32));
    }

    /** [HC-151] A child call's input, placed at the start of its memory (bounded by the caller's). */
    void loadInput(byte[] input) {
        if (input != null) System.arraycopy(input, 0, memory, 0, Math.min(input.length, memory.length));
    }

    private boolean safetyRules() {
        return context == null || context.blockHeight >= Config.VM_SAFETY_ACTIVATION_HEIGHT;
    }

    public Interpreter(byte[] bytecode, long gasLimit, BlockchainContext context) {
        this.bytecode = bytecode;
        this.stack = new Stack<>();
        this.gasRemaining = gasLimit;
        this.context = context;
    }

    /**
     * Executes the bytecode instruction by instruction.
     *
     * Stack Convention (EVM standard): For multi-argument opcodes, arguments are pushed left-to-right.
     * The rightmost argument becomes the stack top and is popped first.
     * Example for JUMPI(address, condition): push(address) then push(condition),
     * JUMPI pops condition first (top), then address (below), and jumps if condition != 0.
     *
     * Self-test verification:
     *   Code: PUSH 100, PUSH 1, JUMPI
     *   Expected: Jump to PC=100 because condition (1) != 0
     */
    public void execute() throws Exception {
        while (pc < bytecode.length) {
            // [HC-057] bounded stack (EVM: 1024). Gas alone did not bound it: the gas limit is
            // fee * 1000, so a well-funded contract could push until every validator ran out of
            // memory (an OutOfMemoryError is not caught by the Exception handlers around execution).
            if (stack.size() > MAX_STACK)
                throw new Exception("Stack overflow (max " + MAX_STACK + ")");
            OpCode op = OpCode.fromByte(bytecode[pc++]);
            if (op == null)
                throw new Exception("Unknown OpCode at " + (pc - 1));

            deductGas(op.getGasCost());

            switch (op) {
                case STOP:
                    return;

                case RETURN:
                    long retOffset = stack.pop();
                    long retLen = stack.pop();
                    checkRange(retOffset, retLen);   // [HC-150]
                    chargeCopy(retLen);   // [HC-151] RETURN cost 0 gas whatever it copied
                    this.returnData = new byte[(int)retLen];
                    System.arraycopy(memory, (int)retOffset, this.returnData, 0, (int)retLen);
                    return;

                case REVERT:
                    long rOff = stack.pop();
                    long rLen = stack.pop();
                    checkRange(rOff, rLen);   // [HC-150]
                    chargeCopy(rLen);   // [HC-151]
                    byte[] rData = new byte[(int) rLen];
                    System.arraycopy(memory, (int) rOff, rData, 0, (int) rLen);
                    throw new RevertException(rData);

                case JUMP:
                    long dest = stack.pop();
                    if (dest < 0 || dest >= bytecode.length) throw new Exception("Invalid JUMP destination");
                    pc = (int) dest;
                    break;

                case JUMPI:
                    // JUMPI(address, condition): Pop condition (on top), then address.
                    // Jump to address if condition != 0.
                    long jiCond   = stack.pop(); // condition is on top (pushed second/rightmost)
                    long jiTarget = stack.pop(); // target is below (pushed first/leftmost)
                    if (jiCond != 0) {
                        if (jiTarget < 0 || jiTarget >= bytecode.length) throw new Exception("Invalid JUMPI destination: " + jiTarget);
                        pc = (int) jiTarget;
                    }
                    break;

                case CALL:
                    long callGas = stack.pop();
                    long toAddr = stack.pop();
                    long callValue = stack.pop();
                    long inOffset = stack.pop();
                    long inLen = stack.pop();
                    long outOffset = stack.pop();
                    long outLen = stack.pop();
                    // [HC-149] callGas comes from the stack: a negative value used to INCREASE the
                    // caller's gas (deductGas of a negative amount), so execution need not terminate
                    if (safetyRules()) {
                        if (callGas < 0) throw new Exception("Negative CALL gas: " + callGas);
                        if (callValue < 0) throw new Exception("Negative CALL value: " + callValue);
                        checkRange(inOffset, inLen);     // [HC-150]
                        checkRange(outOffset, outLen);
                    }

                    // Resolve target address from registry
                    // [HC-057] the registry already maps EVERY account (Blockchain fills it before
                    // execution); the former fallback re-hashed all accounts on every miss, an
                    // O(accounts) scan per CALL for a fixed gas cost
                    String targetAddr = context.addressRegistry.getOrDefault(toAddr, null);

                    if (targetAddr == null) {
                        // Target address not found; execution fails
                        stack.push(0L); // 0 = failure
                        break;
                    }

                    // Check target has code
                    AccountState.Account targetAccount = context.state.getAccount(targetAddr);
                    if (targetAccount == null || targetAccount.getCode() == null) {
                        // Even if no code, transfer value if present
                        if (callValue > 0) {
                            try {
                                context.state.debit(context.contractAddress, callValue);
                                context.state.credit(targetAddr, callValue);
                            } catch (Exception e) {
                                stack.push(0L); // Insufficient funds
                                break;
                            }
                        }
                        stack.push(1L); // Success (value transferred, no code to execute)
                        break;
                    }

                    // [FIX-B4] Reentrancy prevention
                    if (context.callStack.contains(targetAddr)) {
                        stack.push(0L); // Reentrancy detected — fail the call
                        log.warn("[VM] Reentrancy blocked: contract {} attempted to call itself", targetAddr);
                        break;
                    }
                    if (safetyRules() && context.callStack.size() >= MAX_CALL_DEPTH) {
                        stack.push(0L);   // [HC-150] too deep: the call fails, the caller continues
                        break;
                    }
                    context.callStack.add(targetAddr);

                    // Prepare input data
                    byte[] callInput;
                    if (safetyRules()) {
                        callInput = new byte[(int) inLen];   // bounds checked above
                        System.arraycopy(memory, (int) inOffset, callInput, 0, (int) inLen);
                    } else {
                        callInput = new byte[(int)Math.min(inLen, memory.length - inOffset)];
                        if (inLen > 0 && inOffset + inLen <= memory.length) {
                            System.arraycopy(memory, (int)inOffset, callInput, 0, (int)inLen);
                        }
                    }

                    // Deduct gas
                    long childGasLimit = Math.min(callGas, gasRemaining);
                    if (safetyRules()) deductGas(childGasLimit);   // [HC-149] long: the int cast wrapped for callGas >= 2^31
                    else legacyDeductGas((int) childGasLimit);

                    try {
                        AccountState childState;
                        if (v2Rules()) {
                            // [HC-151] the value moves inside the child's state: a failed child is
                            // discarded with it (it used to stay transferred when the child failed)
                            childState = context.state.cloneState();
                            if (callValue > 0) {
                                childState.debit(context.contractAddress, callValue);
                                childState.credit(targetAddr, callValue);
                            }
                        } else {
                            // Transfer value
                            if (callValue > 0) {
                                context.state.debit(context.contractAddress, callValue);
                                context.state.credit(targetAddr, callValue);
                            }
                            // Clone state for child execution
                            childState = context.state.cloneState();
                        }

                        // Create child context
                        Interpreter.BlockchainContext childContext = new Interpreter.BlockchainContext(
                                context.timestamp,
                                context.blockHeight,
                                context.contractAddress, // caller is current contract
                                targetAddr, // target contract
                                callValue,
                                childState,
                                context.hardware,
                                context.currentBlockHash);
                        childContext.events = new java.util.ArrayList<>();

                        // Copy address registry
                        childContext.addressRegistry.putAll(context.addressRegistry);

                        // [FIX-B4] Propagate call stack for reentrancy prevention
                        childContext.callStack.addAll(context.callStack);

                        // Execute child interpreter
                        Interpreter childInterp = new Interpreter(targetAccount.getCode(), childGasLimit, childContext);
                        if (v2Rules()) childInterp.loadInput(callInput);   // [HC-151] it was prepared, never passed
                        childInterp.execute();

                        // Merge child state changes (contract succeeded)
                        context.state.merge(childState);
                        if (v2Rules()) context.events.addAll(childContext.events);   // [HC-151] they were dropped

                        // Copy return data
                        byte[] returnData = childInterp.getReturnData();
                        if (returnData != null && outLen > 0) {
                            int copyLen = safetyRules() ? (int) Math.min(outLen, returnData.length)   // bounds checked above
                                    : (int) Math.min(outLen, Math.min(returnData.length, memory.length - outOffset));
                            System.arraycopy(returnData, 0, memory, (int)outOffset, copyLen);
                        }

                        stack.push(1L); // 1 = success
                    } catch (Exception e) {
                        // Execution failed; revert state is handled by exception propagation
                        stack.push(0L); // 0 = failure
                    } finally {
                        context.callStack.remove(targetAddr); // [FIX-B4]
                    }
                    break;

                case LOG:
                    long topic = stack.pop();
                    long dataLen = stack.pop();
                    long dataOffset = stack.pop();
                    checkRange(dataOffset, dataLen);   // [HC-150]
                    byte[] eventData = new byte[(int)dataLen];
                    System.arraycopy(memory, (int)dataOffset, eventData, 0, (int)dataLen);
                    context.events.add(new ContractEvent(context.contractAddress, topic, eventData, context.timestamp));
                    break;

                case PUSH:
                    stack.push(readLong());
                    if (stack.size() > 1024) throw new Exception("Stack overflow: depth " + stack.size());
                    break;

                case POP:
                    stack.pop();
                    break;

                case DUP:
                    stack.push(stack.peek());
                    if (stack.size() > 1024) throw new Exception("Stack overflow: depth " + stack.size());
                    break;

                case SWAP:
                    long s1 = stack.pop();
                    long s2 = stack.pop();
                    stack.push(s1);
                    stack.push(s2);
                    break;

                case ADD:
                    stack.push(stack.pop() + stack.pop());
                    break;

                case SUB:
                    long b = stack.pop();
                    long a = stack.pop();
                    stack.push(a - b);
                    break;

                case MUL:
                    stack.push(stack.pop() * stack.pop());
                    break;

                case MOD:
                    long mDivisor = stack.pop();
                    if (mDivisor == 0) {
                        stack.pop(); // Pop the dividend
                        stack.push(0L);
                    } else {
                        stack.push(stack.pop() % mDivisor);
                    }
                    break;

                case MLOAD:
                    long mOffset = stack.pop();
                    if (mOffset < 0 || mOffset + 8 > memory.length) throw new Exception("Memory access out of bounds");
                    stack.push(ByteBuffer.wrap(memory, (int)mOffset, 8).order(ByteOrder.BIG_ENDIAN).getLong());
                    break;

                case MSTORE:
                    long mOff = stack.pop();
                    long mVal = stack.pop();
                    if (mOff < 0 || mOff + 8 > memory.length) throw new Exception("Memory access out of bounds");
                    ByteBuffer.wrap(memory, (int)mOff, 8).order(ByteOrder.BIG_ENDIAN).putLong(mVal);
                    break;

                case DIV:
                    long divisor = stack.pop();
                    if (divisor == 0) {
                        stack.pop(); // Pop the dividend
                        stack.push(0L);
                    } else {
                        stack.push(stack.pop() / divisor);
                    }
                    break;

                case EQ:
                    stack.push(stack.pop().equals(stack.pop()) ? 1L : 0L);
                    break;

                case LT:
                    long ltB = stack.pop();
                    long ltA = stack.pop();
                    stack.push(ltA < ltB ? 1L : 0L);
                    break;

                case GT:
                    long gtB = stack.pop();
                    long gtA = stack.pop();
                    stack.push(gtA > gtB ? 1L : 0L);
                    break;

                case AND: {
                    long andB = stack.pop();   // named operands, like LT/GT (Error Prone IdentityBinaryExpression)
                    long andA = stack.pop();
                    stack.push(andA & andB);
                    break;
                }

                case OR: {
                    long orB = stack.pop();
                    long orA = stack.pop();
                    stack.push(orA | orB);
                    break;
                }

                case NOT:
                    stack.push(~stack.pop());
                    break;

                case SLOAD:
                    long sKey = stack.pop();
                    stack.push(context.state.getAccountStorage(context.contractAddress).getOrDefault(sKey, 0L));
                    break;

                case SSTORE:
                    // SSTORE(key, value): Pop value (on top), then key (below).
                    long ssVal = stack.pop(); // value is on top
                    long ssKey = stack.pop(); // key is below
                    context.state.putStorage(context.contractAddress, ssKey, ssVal);
                    break;

                case BALANCE:
                    long addrKey = stack.pop();
                    String resolvedAddr = context.addressRegistry.getOrDefault(addrKey, null);
                    if (resolvedAddr == null && v2Rules()) {
                        // [HC-151] the registry maps every account (as for CALL, HC-057): an unknown
                        // key has no balance. The scan below hashed every address for 20 gas and
                        // then answered with the contract's OWN balance.
                        stack.push(0L);
                        break;
                    }
                    if (resolvedAddr == null) {
                        // Try interpreting as a direct address hash — look up by iterating
                        resolvedAddr = context.state.getAllAddresses().stream()
                            .filter(addr -> {
                                byte[] h = Crypto.hash(addr.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                                return java.nio.ByteBuffer.wrap(h, 0, 8)
                                    .order(java.nio.ByteOrder.BIG_ENDIAN).getLong() == addrKey;
                            })
                            .findFirst()
                            .orElse(context.contractAddress);
                    }
                    stack.push(context.state.getBalance(resolvedAddr));
                    break;

                case SELFBALANCE:
                    stack.push(context.state.getBalance(context.contractAddress));
                    break;

                case VALUE:
                    stack.push(context.value);
                    break;

                case SYSCALL:
                    handleSyscall();
                    break;

                case TIMESTAMP:
                    stack.push(context.timestamp);
                    break;

                case NUMBER:
                    stack.push((long) context.blockHeight);
                    break;

                case CALLER:
                    stack.push(callerToLong(context.caller));
                    break;

                default:
                    throw new Exception("OpCode " + op + " not yet implemented");
            }
        }
    }

    private final Map<String, Long> lastSyscallTime = new java.util.HashMap<>();

    private void handleSyscall() throws Exception {
        long callId = stack.pop();
        deductGas(100);

        // Simple Rate limiting per contract/device
        String rateKey = context.contractAddress + ":" + callId;
        long now = context.timestamp;
        if (lastSyscallTime.containsKey(rateKey) && (now - lastSyscallTime.get(rateKey)) < 1000) {
            throw new Exception("Rate limit exceeded for Syscall " + callId);
        }
        lastSyscallTime.put(rateKey, now);

        java.util.Set<Capability> caps = context.state.getAccountCapabilities(context.contractAddress);

        if (callId == 1) { // READ_SENSOR
            long sensorId = stack.pop();
            if (!hasCapability(caps, Capability.Type.READ_SENSOR, sensorId)) {
                throw new Exception("Unauthorized: Contract lacks READ_SENSOR capability for ID " + sensorId);
            }
            // [HC-058] chain state, not this node's hardware: every node reads the same value
            stack.push(context.state.getLatestReading(sensorId));
        } else if (callId == 2) { // WRITE_ACTUATOR
            long actionId = stack.pop();
            long value = stack.pop();
            if (!hasCapability(caps, Capability.Type.WRITE_ACTUATOR, actionId)) {
                throw new Exception("Unauthorized: Contract lacks WRITE_ACTUATOR capability for ID " + actionId);
            }
            context.hardware.queueActuator(context.currentBlockHash, actionId, value);
        } else {

            throw new Exception("Invalid Syscall ID: " + callId);
        }
    }

    private boolean hasCapability(java.util.Set<Capability> caps, Capability.Type type, long deviceId) {
        return caps.contains(new Capability(type, deviceId));
    }

    /** Pre-activation gas rule, kept only so an old chain replays unchanged. */
    private void legacyDeductGas(int amount) throws Exception {
        gasRemaining -= amount;
        if (gasRemaining < 0)
            throw new Exception("Out of gas");
    }

    private void deductGas(long amount) throws Exception {
        // [HC-149] a negative amount would add gas
        if (amount < 0) throw new Exception("Negative gas amount: " + amount);
        if (amount > gasRemaining) {
            gasRemaining = 0;
            throw new Exception("Out of gas");
        }
        gasRemaining -= amount;
    }

    private long readLong() throws Exception {
        int immediateBytes = OpCode.PUSH.getImmediateBytes();
        if (pc + immediateBytes > bytecode.length)
            throw new Exception("Malformed bytecode: expected " + immediateBytes + " bytes for PUSH");
        ByteBuffer buffer = ByteBuffer.wrap(bytecode, pc, immediateBytes).order(ByteOrder.BIG_ENDIAN);
        pc += immediateBytes;
        return buffer.getLong();
    }

    private long callerToLong(String callerAddress) {
        if (callerAddress == null || callerAddress.isEmpty()) {
            return 0L;
        }
        byte[] callerHash = Crypto.hash(callerAddress.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return ByteBuffer.wrap(callerHash, 0, Long.BYTES).order(ByteOrder.BIG_ENDIAN).getLong();
    }

    public static class BlockchainContext {
        public long timestamp;
        public int blockHeight;
        public String caller;
        public String contractAddress;
        public long value;
        public AccountState state;
        public HardwareManager hardware;
        public String currentBlockHash;
        public java.util.List<ContractEvent> events = new java.util.ArrayList<>();
        public java.util.Map<Long, String> addressRegistry = new java.util.HashMap<>();
        public java.util.Set<String> callStack = new java.util.HashSet<>(); // [FIX A5]

        public BlockchainContext() {}

        public BlockchainContext(long timestamp, int blockHeight, String caller, String contractAddress, long value,
                AccountState state, HardwareManager hardware, String currentBlockHash) {
            this.timestamp = timestamp;
            this.blockHeight = blockHeight;
            this.caller = caller;
            this.contractAddress = contractAddress;
            this.value = value;
            this.state = state;
            this.hardware = hardware;
            this.currentBlockHash = currentBlockHash;
        }

    }

    public long getGasRemaining() {
        return gasRemaining;
    }

    public Stack<Long> getStack() {
        return stack;
    }

    public byte[] getReturnData() {
        return returnData != null ? returnData : new byte[0];
    }
}
