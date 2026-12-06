package com.samourai.sentinel.send;

import timber.log.Timber;

import com.samourai.sentinel.core.SentinelState;
import com.samourai.sentinel.util.FormatsUtil;
import com.samourai.wallet.send.MyTransactionOutPoint;

import org.apache.commons.lang3.tuple.Triple;
import org.bitcoinj.core.Address;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Vector;

public class FeeUtil extends com.samourai.wallet.util.FeeUtil {

    private static String[] providers = {
            "Samourai (bitcoind)",
    };

    private static final int ESTIMATED_INPUT_LEN_P2PKH = 158;       // (148), compressed key (180 uncompressed key)
    private static final int ESTIMATED_INPUT_LEN_P2SH_P2WPKH = 108; // p2sh, includes segwit discount (ex: 146)
    private static final int ESTIMATED_INPUT_LEN_P2WPKH = 85;       // bech32, p2wpkh
    /**
     * #722: the flat size every output was counted at, and still is for
     * P2WPKH, P2SH and P2PKH so those estimates do not move. The serialized
     * sizes are 31, 32 and 34 vB (8 value + 1 length + 22, 23 or 25 script).
     */
    private static final int ESTIMATED_OUTPUT_LEN = 33;

    /**
     * #722: a 32-byte witness program (P2WSH, P2TR) serializes as
     * 8 value + 1 script length + 34 script = 43 vB.
     */
    public static final int ESTIMATED_OUTPUT_LEN_WITNESS_32 = 43;

    private static SuggestedFee suggestedFee = null;
    private static SuggestedFee highFee = null;
    private static SuggestedFee normalFee = null;
    private static SuggestedFee lowFee = null;
    private static List<SuggestedFee> estimatedFees = null;

    private static FeeUtil instance = null;

    private FeeUtil() { ; }

    public static FeeUtil getInstance() {

        if(instance == null)    {
            estimatedFees = new ArrayList<SuggestedFee>();
            highFee = new SuggestedFee();
            suggestedFee = new SuggestedFee();
            lowFee = new SuggestedFee();
            instance = new FeeUtil();
        }

        return instance;
    }

    public String[] getProviders()	 {
        return providers;
    }

    public synchronized SuggestedFee getSuggestedFee() {
        if(suggestedFee != null)    {
            return suggestedFee;
        }
        else    {
            SuggestedFee fee = new SuggestedFee();
            fee.setDefaultPerKB(BigInteger.valueOf(10000L));
            return fee;
        }
    }

    public synchronized void setSuggestedFee(SuggestedFee suggestedFee) {
        FeeUtil.suggestedFee = suggestedFee;
    }

    public synchronized SuggestedFee getHighFee() {
        if(highFee == null)    {
            highFee = getSuggestedFee();
        }

        return highFee;
    }

    public synchronized void setHighFee(SuggestedFee highFee) {
        FeeUtil.highFee = highFee;
    }

    public synchronized SuggestedFee getNormalFee() {
        if(normalFee == null)    {
            normalFee = getSuggestedFee();
        }

        return normalFee;
    }

    public synchronized void setNormalFee(SuggestedFee normalFee) {
        FeeUtil.normalFee = normalFee;
    }

    public synchronized SuggestedFee getLowFee() {
        if(lowFee == null)    {
            lowFee = getSuggestedFee();
        }

        return lowFee;
    }

    public synchronized void setLowFee(SuggestedFee lowFee) {
        FeeUtil.lowFee = lowFee;
    }

    public synchronized List<SuggestedFee> getEstimatedFees() {
        return estimatedFees;
    }

    public synchronized void setEstimatedFees(List<SuggestedFee> estimatedFees) {
        FeeUtil.estimatedFees = estimatedFees;

        switch(estimatedFees.size())    {
            case 1:
                suggestedFee = highFee = normalFee = lowFee = estimatedFees.get(0);
                break;
            case 2:
                suggestedFee = highFee = normalFee = estimatedFees.get(0);
                lowFee = estimatedFees.get(1);
                break;
            case 3:
                highFee = estimatedFees.get(0);
                suggestedFee = estimatedFees.get(1);
                normalFee = estimatedFees.get(1);
                lowFee = estimatedFees.get(2);
                break;
            default:
                break;
        }

    }

    public BigInteger estimatedFee(int inputs, int outputs)   {
        int size = estimatedSize(inputs, outputs);
        return calculateFee(size, getSuggestedFee().getDefaultPerKB());
    }

    public BigInteger estimatedFeeSegwit(int inputsP2PKH, int inputsP2SHP2WPKH, int outputs)   {
        int size = estimatedSizeSegwit(inputsP2PKH, inputsP2SHP2WPKH, outputs);
        return calculateFee(size, getSuggestedFee().getDefaultPerKB());
    }

    public BigInteger estimatedFeeSegwit(int inputsP2PKH, int inputsP2SHP2WPKH, int inputsP2WPKH, int outputs)   {
        int size = estimatedSizeSegwit(inputsP2PKH, inputsP2SHP2WPKH, inputsP2WPKH, outputs);
        return calculateFee(size, getSuggestedFee().getDefaultPerKB());
    }

    /**
     * #722: the fee for a transaction whose outputs are exactly
     * [outputScripts] (the payment and, when there is one, the change),
     * each counted by its own script type.
     */
    public BigInteger estimatedFeeForOutputs(
            final int inputsP2PKH,
            final int inputsP2SHP2WPKH,
            final int inputsP2WPKH,
            final Collection<byte[]> outputScripts)   {
        final int size = estimatedSizeForOutputs(inputsP2PKH, inputsP2SHP2WPKH, inputsP2WPKH, outputScripts);
        return calculateFee(size, getSuggestedFee().getDefaultPerKB());
    }

    public int estimatedSizeForOutputs(
            final int inputsP2PKH,
            final int inputsP2SHP2WPKH,
            final int inputsP2WPKH,
            final Collection<byte[]> outputScripts)   {
        int outputsLen = 0;
        for (final byte[] script : outputScripts) {
            outputsLen += estimatedOutputLen(script);
        }
        return outputsLen + estimatedSizeByOutputKind(inputsP2PKH, inputsP2SHP2WPKH, inputsP2WPKH, 0, 0);
    }

    /**
     * #722: whether [script] is a 32-byte witness program: OP_0 (P2WSH),
     * OP_1 (P2TR) or any later version, then a 32-byte push.
     */
    public static boolean isWitness32Script(final byte[] script) {
        if (script == null || script.length != 34) {
            return false;
        }
        final int version = script[0] & 0xff;
        final boolean versionOpcode = version == 0x00 || (version >= 0x51 && version <= 0x60);
        return versionOpcode && script[1] == 0x20;
    }

    /** #722: the size of one output with this [script], in vB. */
    public static int estimatedOutputLen(final byte[] script) {
        return isWitness32Script(script) ? ESTIMATED_OUTPUT_LEN_WITNESS_32 : ESTIMATED_OUTPUT_LEN;
    }

    public int estimatedSize(int inputs, int outputs)   {
        return (outputs * ESTIMATED_OUTPUT_LEN) + (inputs * ESTIMATED_INPUT_LEN_P2PKH) + inputs + 8 + 1 + 1;
    }

    public int estimatedSizeSegwit(int inputsP2PKH, int inputsP2SHP2WPKH, int outputs)   {
        return (outputs * ESTIMATED_OUTPUT_LEN) + (inputsP2PKH * ESTIMATED_INPUT_LEN_P2PKH) + (inputsP2SHP2WPKH * ESTIMATED_INPUT_LEN_P2SH_P2WPKH) + inputsP2PKH + inputsP2SHP2WPKH + 8 + 1 + 1;
    }

    public int estimatedSizeSegwit(int inputsP2PKH, int inputsP2SHP2WPKH, int inputsP2WPKH, int outputs)   {
        return estimatedSizeByOutputKind(inputsP2PKH, inputsP2SHP2WPKH, inputsP2WPKH, outputs, 0);
    }

    /**
     * #722: [outputsStandard] are counted at the flat 33 vB, [outputsWitness32]
     * (P2WSH, P2TR) at 43 vB. The input terms are unchanged.
     */
    public int estimatedSizeByOutputKind(int inputsP2PKH, int inputsP2SHP2WPKH, int inputsP2WPKH, int outputsStandard, int outputsWitness32)   {
        return (outputsStandard * ESTIMATED_OUTPUT_LEN) + (outputsWitness32 * ESTIMATED_OUTPUT_LEN_WITNESS_32) + (inputsP2PKH * ESTIMATED_INPUT_LEN_P2PKH) + (inputsP2SHP2WPKH * ESTIMATED_INPUT_LEN_P2SH_P2WPKH) + (inputsP2WPKH * ESTIMATED_INPUT_LEN_P2WPKH) + inputsP2PKH + inputsP2SHP2WPKH + inputsP2WPKH + 8 + 1 + 1;
    }

    public BigInteger estimatedFee(int inputs, int outputs, BigInteger feePerKb)   {
        int size = estimatedSize(inputs, outputs);
        return calculateFee(size, feePerKb);
    }

    public BigInteger calculateFee(int txSize, BigInteger feePerKb)   {
        double fee = ((double)txSize / 1000.0 ) * feePerKb.doubleValue();
        if(Math.ceil(fee) < (double)txSize)    {
            Timber.d("adjusted fee:" + BigInteger.valueOf((long)(txSize + (txSize / 20))).longValue());
            return BigInteger.valueOf((long)(txSize + (txSize / 20)));
        }
        else    {
            return BigInteger.valueOf((long)fee);
        }
    }

    public Triple<Integer,Integer,Integer> getOutpointCount(Vector<MyTransactionOutPoint> outpoints) {

        int p2wpkh = 0;
        int p2sh_p2wpkh = 0;
        int p2pkh = 0;

        for(MyTransactionOutPoint out : outpoints)   {
            if(FormatsUtil.Companion.isValidBech32(out.getAddress()))    {
                p2wpkh++;
            }
            else if(Address.fromBase58(SentinelState.Companion.getNetworkParam(), out.getAddress()).isP2SHAddress())    {
                p2sh_p2wpkh++;
            }
            else   {
                p2pkh++;
            }
        }

        return Triple.of(p2pkh, p2sh_p2wpkh, p2wpkh);
    }

    public void sanitizeFee()  {
        if(FeeUtil.getInstance().getSuggestedFee().getDefaultPerKB().longValue() < 1000L)    {
            SuggestedFee suggestedFee = new SuggestedFee();
            suggestedFee.setDefaultPerKB(BigInteger.valueOf(1200L));
            Timber.d("adjusted fee:" + suggestedFee.getDefaultPerKB().longValue());
            FeeUtil.getInstance().setSuggestedFee(suggestedFee);
        }
    }

}
