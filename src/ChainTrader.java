import org.web3j.abi.FunctionEncoder;
import org.web3j.abi.FunctionReturnDecoder;
import org.web3j.abi.TypeReference;
import org.web3j.abi.datatypes.*;
import org.web3j.abi.datatypes.generated.Uint256;
import org.web3j.abi.datatypes.generated.Uint24;
import org.web3j.abi.datatypes.generated.Uint160;
import org.web3j.crypto.Credentials;
import org.web3j.protocol.Web3j;
import org.web3j.protocol.Web3jService;
import org.web3j.protocol.core.*;
import org.web3j.protocol.core.methods.request.Transaction;
import org.web3j.protocol.core.methods.response.*;
import org.web3j.protocol.websocket.WebSocketService;
import org.web3j.protocol.http.HttpService;
import org.web3j.tx.RawTransactionManager;
import org.web3j.utils.Numeric;

import java.math.*;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.*;

final class ChainTrader implements AutoCloseable {
    static final String V2_ROUTER = "0x10ED43C718714eb63d5aA57B78B54704E256024E";
    static final String V3_ROUTER = "0x1b81D678ffb9C0263b24A97847620C99d213eB14";
    static final String V3_QUOTER = "0xB048Bbc1Ee6b733FFfCFb9e9CeF7375518e25997";
    static final int[] V3_FEES = {100, 500, 2500, 10000};
    static final String USDT = "0x55d398326f99059fF775485246999027B3197955";
    static final String WBNB = "0xbb4CdB9CBd36B01bD1cBaEBF2De08d9173bc095c";
    static final String TRANSFER_TOPIC = "0xddf252ad1be2c89b69c2b068fc378daa952ba7f163c4a11628f55a4df523b3ef";

    final Web3jService service;
    final Web3j web3;
    final Credentials wallet;
    final RawTransactionManager tx;

    record Plan(
        String venue,
        List<String> path,
        int[] fees,
        String router,
        BigInteger input,
        BigInteger estimatedOutput,
        BigInteger minimumOutput,
        double executedPriceUsd,
        double impactPercent,
        double roundTripLossPercent,
        long createdAtMs
    ) {}

    record ExecutionResult(
        String swapHash,
        String approveHash,
        String status,
        BigInteger receivedRaw,
        String message
    ) {}

    ChainTrader(String endpoint, char[] privateKey) throws Exception {
        service = connect(endpoint);
        web3 = Web3j.build(service);
        try {
            if (!BigInteger.valueOf(56).equals(web3.ethChainId().send().getChainId()))
                throw new IllegalArgumentException("RPC 不是 BSC 主网（chainId 56）。");
        } catch (Exception e) {
            web3.shutdown();
            service.close();
            throw new IllegalStateException(safeError(e, endpoint));
        }
        wallet = Credentials.create(new String(privateKey));
        tx = new RawTransactionManager(web3, wallet, 56L);
    }

    static String safeError(Exception e, String endpoint) {
        String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        return endpoint == null || endpoint.isEmpty() ? message : message.replace(endpoint, "[节点地址]");
    }

    static void checkQuota(String endpoint) throws Exception {
        URI uri = URI.create(endpoint.startsWith("wss://") ? "https://" + endpoint.substring(6) : endpoint);
        HttpRequest req = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(8)).header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString("{\"jsonrpc\":\"2.0\",\"method\":\"eth_chainId\",\"params\":[],\"id\":1}")).build();
        try {
            HttpResponse<String> response = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).build().send(req, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 402 && response.body().contains("Out of CU"))
                throw new IllegalStateException("节点额度已用完（HTTP 402 / Out of CU）。请在服务商后台检查 CU 余额或更换节点。");
            if (response.statusCode() == 401 || response.statusCode() == 403)
                throw new IllegalStateException("节点拒绝访问（HTTP " + response.statusCode() + "）。请检查访问令牌和节点设置。");
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception ignored) {
            /* Some WebSocket providers do not expose HTTP at the same URL. */
        }
    }

    static Web3jService connect(String endpoint) throws Exception {
        if (endpoint.startsWith("wss://")) {
            checkQuota(endpoint);
            WebSocketService ws = new WebSocketService(endpoint, false);
            try {
                ws.connect();
                return ws;
            } catch (Exception e) {
                ws.close();
                throw new IllegalStateException("WebSocket 握手失败：" + safeError(e, endpoint));
            }
        }
        if (endpoint.startsWith("https://")) {
            checkQuota(endpoint);
            return new HttpService(endpoint);
        }
        throw new IllegalArgumentException("节点必须以 wss:// 或 https:// 开头。");
    }

    static BigInteger testNode(String endpoint) throws Exception {
        Web3jService service = connect(endpoint);
        Web3j web3 = Web3j.build(service);
        try {
            return web3.ethChainId().send().getChainId();
        } catch (Exception e) {
            throw new IllegalStateException(safeError(e, endpoint));
        } finally {
            web3.shutdown();
            service.close();
        }
    }

    String address() {
        return wallet.getAddress();
    }

    static Function fn(String name, List<Type> inputs, List<TypeReference<?>> outputs) {
        return new Function(name, inputs, outputs);
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    List<Type> call(String contract, Function function) throws Exception {
        String data = FunctionEncoder.encode(function);
        EthCall answer = web3.ethCall(
            Transaction.createEthCallTransaction(wallet.getAddress(), contract, data),
            DefaultBlockParameterName.LATEST
        ).send();
        if (answer.hasError() || answer.isReverted() || answer.getValue() == null || "0x".equals(answer.getValue()))
            throw new IllegalStateException("合约报价失败：" + (answer.hasError() ? answer.getError().getMessage() : answer.getRevertReason()));
        return (List) FunctionReturnDecoder.decode(answer.getValue(), function.getOutputParameters());
    }

    BigInteger balance(String token) throws Exception {
        return (BigInteger) call(token, fn("balanceOf", List.of(new Address(address())), List.of(new TypeReference<Uint256>() {}))).get(0).getValue();
    }

    int decimals(String token) throws Exception {
        BigInteger value = (BigInteger) call(token, fn("decimals", List.of(), List.of(new TypeReference<Uint256>() {}))).get(0).getValue();
        int decimals = value.intValueExact();
        if (decimals < 0 || decimals > 36) throw new IllegalStateException("代币精度超出支持范围。");
        return decimals;
    }

    BigInteger allowance(String token, String spender) throws Exception {
        return (BigInteger) call(token, fn("allowance", List.of(new Address(address()), new Address(spender)), List.of(new TypeReference<Uint256>() {}))).get(0).getValue();
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    BigInteger quoteV2(BigInteger amount, List<String> path) throws Exception {
        DynamicArray<Address> route = new DynamicArray<>(Address.class, path.stream().map(Address::new).toList());
        List<Type> result = call(V2_ROUTER, fn("getAmountsOut", List.of(new Uint256(amount), route), List.of(new TypeReference<DynamicArray<Uint256>>() {})));
        List<Uint256> amounts = (List) result.get(0).getValue();
        return amounts.get(amounts.size() - 1).getValue();
    }

    static final class V3QuoteSingle extends StaticStruct {
        V3QuoteSingle(String in, String out, BigInteger amount, int fee) {
            super(new Address(in), new Address(out), new Uint256(amount), new Uint24(fee), new Uint160(BigInteger.ZERO));
        }
    }

    static final class V3SwapSingle extends StaticStruct {
        V3SwapSingle(String in, String out, int fee, String recipient, BigInteger amount, BigInteger minimum) {
            super(new Address(in), new Address(out), new Uint24(fee), new Address(recipient),
                new Uint256(System.currentTimeMillis() / 1000 + 90), new Uint256(amount), new Uint256(minimum), new Uint160(BigInteger.ZERO));
        }
    }

    static final class V3SwapMulti extends DynamicStruct {
        V3SwapMulti(byte[] path, String recipient, BigInteger amount, BigInteger minimum) {
            super(new DynamicBytes(path), new Address(recipient),
                new Uint256(System.currentTimeMillis() / 1000 + 90), new Uint256(amount), new Uint256(minimum));
        }
    }

    static byte[] v3Path(List<String> path, int[] fees) {
        if (path.size() != fees.length + 1) throw new IllegalArgumentException("V3 路由费用数量不匹配。");
        byte[] data = new byte[20 + fees.length * 23];
        int at = 0;
        for (int i = 0; i < path.size(); i++) {
            byte[] address = Numeric.hexStringToByteArray(path.get(i));
            if (address.length != 20) throw new IllegalArgumentException("V3 路由地址无效。");
            System.arraycopy(address, 0, data, at, 20);
            at += 20;
            if (i < fees.length) {
                int fee = fees[i];
                if (fee <= 0 || fee > 1000000) throw new IllegalArgumentException("V3 手续费无效。");
                data[at++] = (byte) (fee >> 16);
                data[at++] = (byte) (fee >> 8);
                data[at++] = (byte) fee;
            }
        }
        return data;
    }

    BigInteger quoteV3(BigInteger amount, List<String> path, int[] fees) throws Exception {
        Function f;
        if (fees.length == 1)
            f = fn("quoteExactInputSingle", List.of(new V3QuoteSingle(path.get(0), path.get(1), amount, fees[0])), List.of(new TypeReference<Uint256>() {}));
        else
            f = fn("quoteExactInput", List.of(new DynamicBytes(v3Path(path, fees)), new Uint256(amount)), List.of(new TypeReference<Uint256>() {}));
        return (BigInteger) call(V3_QUOTER, f).get(0).getValue();
    }

    BigInteger quotePlan(BigInteger amount, Plan p) throws Exception {
        return "V2".equals(p.venue()) ? quoteV2(amount, p.path()) : quoteV3(amount, p.path(), p.fees());
    }

    BigInteger bestReverseUsdtQuote(String token, BigInteger tokenAmount, boolean allowV3) {
        BigInteger best = BigInteger.ZERO;
        for (List<String> path : List.of(List.of(token, USDT), List.of(token, WBNB, USDT))) {
            try {
                BigInteger out = quoteV2(tokenAmount, path);
                if (out.compareTo(best) > 0) best = out;
            } catch (Exception ignored) {}
        }
        if (allowV3) {
            for (int fee : V3_FEES) {
                try {
                    BigInteger out = quoteV3(tokenAmount, List.of(token, USDT), new int[]{fee});
                    if (out.compareTo(best) > 0) best = out;
                } catch (Exception ignored) {}
            }
            for (int firstFee : V3_FEES) {
                for (int secondFee : new int[]{100, 500, 2500}) {
                    try {
                        BigInteger out = quoteV3(tokenAmount, List.of(token, WBNB, USDT), new int[]{firstFee, secondFee});
                        if (out.compareTo(best) > 0) best = out;
                    } catch (Exception ignored) {}
                }
            }
        }
        return best;
    }

    Plan plan(String token, int decimals, BigDecimal usdtAmount, double alphaPrice, double maxDeviation, double maxImpact, double slippage) throws Exception {
        return plan(token, decimals, usdtAmount, alphaPrice, maxDeviation, maxImpact, slippage, false, true);
    }

    Plan plan(String token, int decimals, BigDecimal usdtAmount, double alphaPrice, double maxDeviation,
              double maxImpact, double slippage, boolean hasTransferTax, boolean verifyExitRoute) throws Exception {
        if (!token.matches("0x[0-9a-fA-F]{40}") || token.equalsIgnoreCase(USDT) || decimals < 0 || decimals > 36)
            throw new IllegalArgumentException("代币地址或精度无效。");
        if (alphaPrice <= 0) throw new IllegalArgumentException("行情价格无效。");
        BigInteger input = usdtAmount.movePointRight(18).toBigIntegerExact();
        if (input.signum() <= 0 || balance(USDT).compareTo(input) < 0)
            throw new IllegalStateException("钱包 USDT 余额不足。");
        if (web3.ethGetBalance(address(), DefaultBlockParameterName.LATEST).send().getBalance()
            .compareTo(new BigDecimal("0.003").movePointRight(18).toBigInteger()) < 0)
            throw new IllegalStateException("BNB 燃料余额低于 0.003。");

        Plan bestPlan = null;
        BigInteger best = BigInteger.ZERO;
        for (List<String> path : List.of(List.of(USDT, token), List.of(USDT, WBNB, token))) {
            try {
                BigInteger out = quoteV2(input, path);
                if (out.compareTo(best) > 0) {
                    best = out;
                    bestPlan = new Plan("V2", path, new int[0], V2_ROUTER, input, out, BigInteger.ZERO, 0, 0, 0, System.currentTimeMillis());
                }
            } catch (Exception ignored) {}
        }
        if (!hasTransferTax) {
            for (int fee : V3_FEES) {
                List<String> path = List.of(USDT, token);
                try {
                    BigInteger out = quoteV3(input, path, new int[]{fee});
                    if (out.compareTo(best) > 0) {
                        best = out;
                        bestPlan = new Plan("V3", path, new int[]{fee}, V3_ROUTER, input, out, BigInteger.ZERO, 0, 0, 0, System.currentTimeMillis());
                    }
                } catch (Exception ignored) {}
            }
            for (int firstFee : new int[]{100, 500, 2500}) {
                for (int secondFee : V3_FEES) {
                    List<String> path = List.of(USDT, WBNB, token);
                    int[] fees = {firstFee, secondFee};
                    try {
                        BigInteger out = quoteV3(input, path, fees);
                        if (out.compareTo(best) > 0) {
                            best = out;
                            bestPlan = new Plan("V3", path, fees, V3_ROUTER, input, out, BigInteger.ZERO, 0, 0, 0, System.currentTimeMillis());
                        }
                    } catch (Exception ignored) {}
                }
            }
        }
        if (bestPlan == null || best.signum() <= 0) {
            if (hasTransferTax)
                throw new IllegalStateException("该代币含转账税（已自动禁用 V3），且 PancakeSwap V2 无可用路由。");
            throw new IllegalStateException("PancakeSwap V2/V3 没有可用的 USDT 路由。");
        }
        BigDecimal outputTokens = new BigDecimal(best).movePointLeft(decimals);
        double executionPrice = usdtAmount.divide(outputTokens, MathContext.DECIMAL64).doubleValue();
        if (executionPrice > alphaPrice * (1 + maxDeviation / 100))
            throw new IllegalStateException(String.format(Locale.ROOT,
                "链上买入单价 $%.6g 比信号价高出超过 %.1f%%，跳过买入。", executionPrice, maxDeviation));

        BigInteger smallInput = input.divide(BigInteger.TEN);
        double impact = 0;
        if (smallInput.signum() > 0) {
            BigInteger smallOut = quotePlan(smallInput, bestPlan);
            if (smallOut.signum() > 0) {
                impact = Math.max(0, 100 * (1 - new BigDecimal(best)
                    .divide(new BigDecimal(smallOut).multiply(BigDecimal.TEN), MathContext.DECIMAL64).doubleValue()));
            }
        }
        if (impact > maxImpact)
            throw new IllegalStateException(String.format(Locale.ROOT, "链上价格冲击 %.2f%% 超过上限 %.1f%%。", impact, maxImpact));

        double roundTripLoss = 0;
        if (verifyExitRoute) {
            BigInteger reverseUsdt = bestReverseUsdtQuote(token, best, !hasTransferTax);
            if (reverseUsdt.signum() <= 0)
                throw new IllegalStateException("链上未找到反向卖出回 USDT 的可用池，已拦截买入。");
            roundTripLoss = Math.max(0, 100 * (1 - new BigDecimal(reverseUsdt).divide(new BigDecimal(input), MathContext.DECIMAL64).doubleValue()));
            if (roundTripLoss > 25.0)
                throw new IllegalStateException(String.format(Locale.ROOT,
                    "买卖往返预估损耗高达 %.1f%%（疑似深滑点/暗税/流动性不足），已拦截。", roundTripLoss));
        }

        BigInteger minOut = new BigDecimal(best).multiply(BigDecimal.valueOf(1 - slippage / 100)).toBigInteger();
        return new Plan(bestPlan.venue(), bestPlan.path(), bestPlan.fees(), bestPlan.router(),
            input, best, minOut, executionPrice, impact, roundTripLoss, System.currentTimeMillis());
    }

    Plan sellPlan(String token, int decimals, BigDecimal tokenAmount, double alphaPrice,
                  double maxDeviation, double maxImpact, double slippage, boolean hasTransferTax) throws Exception {
        if (!token.matches("0x[0-9a-fA-F]{40}") || token.equalsIgnoreCase(USDT) || decimals < 0 || decimals > 36)
            throw new IllegalArgumentException("代币地址或精度无效。");
        if (alphaPrice <= 0 || tokenAmount.signum() <= 0)
            throw new IllegalArgumentException("卖出数量或行情价格无效。");
        BigInteger input = tokenAmount.movePointRight(decimals).toBigIntegerExact();
        if (balance(token).compareTo(input) < 0)
            throw new IllegalStateException("代币余额不足。");
        if (web3.ethGetBalance(address(), DefaultBlockParameterName.LATEST).send().getBalance()
            .compareTo(new BigDecimal("0.003").movePointRight(18).toBigInteger()) < 0)
            throw new IllegalStateException("BNB 燃料余额低于 0.003。");

        Plan bestPlan = null;
        BigInteger best = BigInteger.ZERO;
        for (List<String> path : List.of(List.of(token, USDT), List.of(token, WBNB, USDT))) {
            try {
                BigInteger out = quoteV2(input, path);
                if (out.compareTo(best) > 0) {
                    best = out;
                    bestPlan = new Plan("V2", path, new int[0], V2_ROUTER, input, out, BigInteger.ZERO, 0, 0, 0, System.currentTimeMillis());
                }
            } catch (Exception ignored) {}
        }
        if (!hasTransferTax) {
            for (int fee : V3_FEES) {
                List<String> path = List.of(token, USDT);
                try {
                    BigInteger out = quoteV3(input, path, new int[]{fee});
                    if (out.compareTo(best) > 0) {
                        best = out;
                        bestPlan = new Plan("V3", path, new int[]{fee}, V3_ROUTER, input, out, BigInteger.ZERO, 0, 0, 0, System.currentTimeMillis());
                    }
                } catch (Exception ignored) {}
            }
            for (int firstFee : V3_FEES) {
                for (int secondFee : new int[]{100, 500, 2500}) {
                    List<String> path = List.of(token, WBNB, USDT);
                    int[] fees = {firstFee, secondFee};
                    try {
                        BigInteger out = quoteV3(input, path, fees);
                        if (out.compareTo(best) > 0) {
                            best = out;
                            bestPlan = new Plan("V3", path, fees, V3_ROUTER, input, out, BigInteger.ZERO, 0, 0, 0, System.currentTimeMillis());
                        }
                    } catch (Exception ignored) {}
                }
            }
        }
        if (bestPlan == null || best.signum() <= 0)
            throw new IllegalStateException("PancakeSwap V2/V3 没有可用的卖出路由。");
        double outputUsdt = new BigDecimal(best).movePointLeft(18).doubleValue();
        double executionPrice = outputUsdt / tokenAmount.doubleValue();
        if (executionPrice < alphaPrice * (1 - maxDeviation / 100))
            throw new IllegalStateException("链上卖出报价低于行情价格允许范围。");
        BigInteger smallInput = input.divide(BigInteger.TEN);
        double impact = 0;
        if (smallInput.signum() > 0) {
            BigInteger smallOut = quotePlan(smallInput, bestPlan);
            if (smallOut.signum() > 0) {
                impact = Math.max(0, 100 * (1 - new BigDecimal(best)
                    .divide(new BigDecimal(smallOut).multiply(BigDecimal.TEN), MathContext.DECIMAL64).doubleValue()));
            }
        }
        if (impact > maxImpact) throw new IllegalStateException("链上价格冲击超过上限。");
        BigInteger minOut = new BigDecimal(best).multiply(BigDecimal.valueOf(1 - slippage / 100)).toBigInteger();
        return new Plan(bestPlan.venue(), bestPlan.path(), bestPlan.fees(), bestPlan.router(),
            input, best, minOut, executionPrice, impact, 0, System.currentTimeMillis());
    }

    Plan sellPlan(String token, int decimals, BigDecimal tokenAmount, double alphaPrice,
                  double maxDeviation, double maxImpact, double slippage) throws Exception {
        return sellPlan(token, decimals, tokenAmount, alphaPrice, maxDeviation, maxImpact, slippage, false);
    }

    ExecutionResult buyWithReceipt(Plan plan) throws Exception {
        return executeWithReceipt(plan);
    }

    ExecutionResult sellWithReceipt(Plan plan) throws Exception {
        return executeWithReceipt(plan);
    }

    synchronized ExecutionResult executeWithReceipt(Plan plan) throws Exception {
        if (System.currentTimeMillis() - plan.createdAtMs() > 25_000L) {
            BigInteger fresh = quotePlan(plan.input(), plan);
            if (fresh.compareTo(plan.minimumOutput()) < 0)
                throw new IllegalStateException("报价已过期且最新可兑数量低于滑点保护下限，已取消发送。");
        }
        String inputToken = plan.path().get(0);
        String outputToken = plan.path().get(plan.path().size() - 1);
        BigInteger gasPrice = web3.ethGasPrice().send().getGasPrice();
        String approveHash = "";
        BigInteger approved = allowance(inputToken, plan.router());
        if (approved.compareTo(plan.input()) < 0) {
            if (approved.signum() > 0) {
                Function reset = fn("approve", List.of(new Address(plan.router()), new Uint256(BigInteger.ZERO)), List.of());
                String resetHash = send(inputToken, reset, gasPrice, BigInteger.valueOf(100000));
                if (!"0x1".equals(waitApproveReceipt(resetHash).getStatus()))
                    throw new IllegalStateException("授权清零失败：" + resetHash);
            }
            Function approve = fn("approve", List.of(new Address(plan.router()), new Uint256(plan.input())), List.of());
            approveHash = send(inputToken, approve, gasPrice, BigInteger.valueOf(100000));
            TransactionReceipt receipt = waitApproveReceipt(approveHash);
            if (!"0x1".equals(receipt.getStatus()))
                throw new IllegalStateException("代币授权失败：" + approveHash);
        }

        BigInteger refreshed = quotePlan(plan.input(), plan);
        if (refreshed.compareTo(plan.minimumOutput()) < 0)
            throw new IllegalStateException("授权后最新报价已低于最低获得数量，未发送主交易。");

        Function swap;
        if ("V2".equals(plan.venue())) {
            DynamicArray<Address> path = new DynamicArray<>(Address.class, plan.path().stream().map(Address::new).toList());
            swap = fn("swapExactTokensForTokensSupportingFeeOnTransferTokens",
                List.of(new Uint256(plan.input()), new Uint256(plan.minimumOutput()), path,
                    new Address(address()), new Uint256(System.currentTimeMillis() / 1000 + 90)), List.of());
        } else if (plan.fees().length == 1) {
            swap = fn("exactInputSingle", List.of(new V3SwapSingle(
                plan.path().get(0), plan.path().get(1), plan.fees()[0], address(), plan.input(), plan.minimumOutput()
            )), List.of(new TypeReference<Uint256>() {}));
        } else {
            swap = fn("exactInput", List.of(new V3SwapMulti(
                v3Path(plan.path(), plan.fees()), address(), plan.input(), plan.minimumOutput()
            )), List.of(new TypeReference<Uint256>() {}));
        }

        String data = FunctionEncoder.encode(swap);
        EthCall simulation = web3.ethCall(
            Transaction.createEthCallTransaction(address(), plan.router(), data),
            DefaultBlockParameterName.PENDING
        ).send();
        if (simulation.hasError() || simulation.isReverted())
            throw new IllegalStateException("交易模拟失败，未发送。");
        EthEstimateGas estimate = web3.ethEstimateGas(
            Transaction.createFunctionCallTransaction(address(), null, gasPrice, null, plan.router(), data)
        ).send();
        if (estimate.hasError() || estimate.getAmountUsed() == null)
            throw new IllegalStateException("无法估算燃料，未发送。");
        BigInteger gasLimit = estimate.getAmountUsed().multiply(BigInteger.valueOf(13)).divide(BigInteger.TEN);
        if (gasLimit.compareTo(BigInteger.valueOf(900000)) > 0)
            throw new IllegalStateException("燃料估算过高，未发送。");

        String swapHash = send(plan.router(), swap, gasPrice, gasLimit);
        Optional<TransactionReceipt> maybeReceipt = waitReceiptOptional(swapHash, 16);
        if (maybeReceipt.isEmpty()) {
            return new ExecutionResult(swapHash, approveHash, "PENDING", BigInteger.ZERO, "交易已广播，等待区块确认");
        }
        TransactionReceipt swapReceipt = maybeReceipt.get();
        if (!"0x1".equals(swapReceipt.getStatus())) {
            return new ExecutionResult(swapHash, approveHash, "REVERTED", BigInteger.ZERO, "链上执行回滚（status=0x0），未成交");
        }
        BigInteger received = parseReceivedAmount(swapReceipt, outputToken, address());
        return new ExecutionResult(swapHash, approveHash, "CONFIRMED", received, "链上成交已确认");
    }

    ExecutionResult checkPendingSwap(String swapHash, String outputToken, String approveHash) throws Exception {
        Optional<TransactionReceipt> r = web3.ethGetTransactionReceipt(swapHash).send().getTransactionReceipt();
        if (r.isEmpty()) {
            return new ExecutionResult(swapHash, approveHash, "PENDING", BigInteger.ZERO, "仍在等待链上确认");
        }
        TransactionReceipt receipt = r.get();
        if (!"0x1".equals(receipt.getStatus())) {
            return new ExecutionResult(swapHash, approveHash, "REVERTED", BigInteger.ZERO, "链上执行回滚（status=0x0）");
        }
        BigInteger received = parseReceivedAmount(receipt, outputToken, address());
        return new ExecutionResult(swapHash, approveHash, "CONFIRMED", received, "链上成交已确认");
    }

    static BigInteger parseReceivedAmount(TransactionReceipt receipt, String outputToken, String recipient) {
        if (receipt == null || receipt.getLogs() == null) return BigInteger.ZERO;
        String targetContract = outputToken.toLowerCase(Locale.ROOT);
        String recipientTopic = "0x" + "0".repeat(24) + recipient.toLowerCase(Locale.ROOT).replace("0x", "");
        BigInteger total = BigInteger.ZERO;
        for (Log log : receipt.getLogs()) {
            if (log.isRemoved() || log.getTopics() == null || log.getTopics().size() < 3) continue;
            if (!targetContract.equalsIgnoreCase(log.getAddress())) continue;
            if (!TRANSFER_TOPIC.equalsIgnoreCase(log.getTopics().get(0))) continue;
            if (!recipientTopic.equalsIgnoreCase(log.getTopics().get(2))) continue;
            String data = log.getData();
            if (data != null && data.matches("0x[0-9a-fA-F]{64}")) {
                total = total.add(new BigInteger(data.substring(2), 16));
            }
        }
        return total;
    }

    String send(String to, Function function, BigInteger gasPrice, BigInteger gasLimit) throws Exception {
        EthSendTransaction sent = tx.sendTransaction(gasPrice, gasLimit, to, FunctionEncoder.encode(function), BigInteger.ZERO);
        if (sent.hasError() || sent.getTransactionHash() == null)
            throw new IllegalStateException("发送交易失败：" + (sent.hasError() ? sent.getError().getMessage() : "没有交易哈希"));
        return sent.getTransactionHash();
    }

    TransactionReceipt waitApproveReceipt(String hash) throws Exception {
        Optional<TransactionReceipt> r = waitReceiptOptional(hash, 30);
        if (r.isPresent()) return r.get();
        throw new IllegalStateException("授权交易未在 60 秒内确认，请查询哈希后再操作：" + hash);
    }

    Optional<TransactionReceipt> waitReceiptOptional(String hash, int attempts) throws Exception {
        for (int i = 0; i < attempts; i++) {
            Thread.sleep(2000);
            Optional<TransactionReceipt> r = web3.ethGetTransactionReceipt(hash).send().getTransactionReceipt();
            if (r.isPresent()) return r;
        }
        return Optional.empty();
    }

    @Override
    public void close() {
        web3.shutdown();
        try {
            service.close();
        } catch (Exception ignored) {}
    }
}
