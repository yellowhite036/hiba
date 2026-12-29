package org.gslab.asklog;

import java.math.BigInteger;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.gslab.tpm.blockchain.RpcHttp;
import org.gslab.util.DeviceWallet;
import org.web3j.abi.FunctionEncoder;
import org.web3j.abi.FunctionReturnDecoder;
import org.web3j.abi.TypeReference;
import org.web3j.abi.datatypes.Address;
import org.web3j.abi.datatypes.Function;
import org.web3j.abi.datatypes.Type;
import org.web3j.abi.datatypes.Utf8String;
import org.web3j.abi.datatypes.generated.Bytes32;
import org.web3j.abi.datatypes.generated.Uint64;
import org.web3j.abi.datatypes.generated.Uint8;
import org.web3j.crypto.Credentials;
import org.web3j.crypto.Hash;
import org.web3j.protocol.Web3j;
import org.web3j.protocol.core.DefaultBlockParameterName;
import org.web3j.protocol.core.methods.request.Transaction;
import org.web3j.protocol.core.methods.response.EthCall;
import org.web3j.protocol.core.methods.response.EthSendTransaction;
import org.web3j.protocol.core.methods.response.TransactionReceipt;
import org.web3j.tx.FastRawTransactionManager;
import org.web3j.tx.response.PollingTransactionReceiptProcessor;

/** AskLog 合約的讀寫；用這台的設備錢包，和檔案上鏈共用 nonce */
final class AskLogChain implements AskLog.Chain {

    private static final BigInteger GAS_LIMIT = BigInteger.valueOf(500_000);

    private final Web3j web3j;
    private final String contract;
    private final Path dir;
    private Credentials wallet;

    AskLogChain(String rpcUrl, String contract, Path dir) {
        this.web3j = Web3j.build(RpcHttp.service(rpcUrl));
        this.contract = contract;
        this.dir = dir;
    }

    private synchronized Credentials wallet() throws Exception {
        if (wallet == null) {
            wallet = DeviceWallet.loadOrCreate(dir);
        }
        return wallet;
    }

    @SuppressWarnings("rawtypes")
    private static List<Type> fields(AskLog.Entry e) {
        return List.of(new Uint8(e.kind()), id(e.id()), new Utf8String(e.peer()), new Uint8(e.outcome()),
                new Uint64(e.at()), bytes32(e.question()), bytes32(e.answer()), bytes32(e.context()));
    }

    private static Bytes32 bytes32(String hex) {
        return new Bytes32(HexFormat.of().parseHex(hex));
    }

    /** 編號是隨機值，直接取雜湊放進 32 bytes */
    static Bytes32 id(String id) {
        return new Bytes32(Hash.sha3(id.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }

    @Override
    @SuppressWarnings("rawtypes")
    public int check(AskLog.Entry e) throws Exception {
        List<Type> in = new ArrayList<>();
        in.add(new Address(wallet().getAddress()));
        in.addAll(fields(e));
        Function f = new Function("check", in, List.of(new TypeReference<Uint8>() {}));
        EthCall r = call(FunctionEncoder.encode(f));
        List<Type> out = r.hasError() || r.isReverted() ? List.of()
                : FunctionReturnDecoder.decode(r.getValue(), f.getOutputParameters());
        if (out.isEmpty()) {
            throw new IllegalStateException("AskLog contract did not answer");
        }
        return ((BigInteger) out.get(0).getValue()).intValue();
    }

    private EthCall call(String data) throws Exception {
        return web3j.ethCall(Transaction.createEthCallTransaction(wallet().getAddress(), contract, data),
                DefaultBlockParameterName.LATEST).send();
    }

    @Override
    public String send(AskLog.Entry e) throws Exception {
        String data = FunctionEncoder.encode(new Function("record", fields(e), List.of()));
        EthCall sim = call(data);
        if (sim.isReverted() || sim.hasError()) {
            throw new AskLog.Refused(sim.isReverted() ? String.valueOf(sim.getRevertReason()) : sim.getError().getMessage());
        }
        long chainId = web3j.ethChainId().send().getChainId().longValue();
        FastRawTransactionManager tm = DeviceWallet.txManager(web3j, wallet(), chainId,
                new PollingTransactionReceiptProcessor(web3j, 1000, 60));
        EthSendTransaction sent = tm.sendTransaction(BigInteger.ZERO, GAS_LIMIT, contract, data, BigInteger.ZERO);
        if (sent.hasError()) {
            tm.resetNonce();
            throw new IllegalStateException("transaction rejected by the node: " + sent.getError().getMessage());
        }
        return sent.getTransactionHash();
    }

    @Override
    public long blockOf(String tx) throws Exception {
        Optional<TransactionReceipt> r = web3j.ethGetTransactionReceipt(tx).send().getTransactionReceipt();
        if (r.isPresent()) {
            return r.get().isStatusOK() ? r.get().getBlockNumber().longValue() : -1;
        }
        return web3j.ethGetTransactionByHash(tx).send().getTransaction().isPresent() ? 0 : -1;
    }
}
