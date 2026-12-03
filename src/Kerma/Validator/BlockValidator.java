package Kerma.Validator;

import Kerma.Dto.BlockDto;
import Kerma.Dto.BlockEntry;
import Kerma.Dto.CoinbaseTransaction.CoinbaseTransactionFields;
import Kerma.Dto.TransactionDto;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.PrintWriter;
import java.math.BigInteger;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.Set;

public class BlockValidator {

  private static final ObjectMapper objectMapper = new ObjectMapper();

  public static int isBlockValid(BlockDto blockDto, Map<String, BlockEntry> knownBlocksEntryMap, String hash,
                                 Map<String, TransactionDto> knownObjectsMap, Set<PrintWriter> activeConnectionsWriters,
                                 Map<String, Integer> invalidIds, Set<String> notYetVerifiedIds) {
    //check if it was already processed
    if (knownBlocksEntryMap.containsKey(hash)) {
      return 1;
    } else if (invalidIds.get(hash) != null) {
      return invalidIds.get(hash);
    }

    //exact format checks
    if (blockDto.T() == null) {
      return -2;
    }
    if (!isValidHex(blockDto.nonce())) {
      return -2;
    }

    long currentTimestamp = Instant.now().getEpochSecond();
    if (blockDto.created() > currentTimestamp) {
      return -4;
    }
    if (blockDto.created() <= 0) {
      return -2;
    }
    if (blockDto.miner() != null && isNotAsciiPrintable(blockDto.miner())) {
      return -2;
    }
    if (blockDto.note() != null && isNotAsciiPrintable(blockDto.note())) {
      return -2;
    }
    if (blockDto.txids() == null) {
      return -2;
    }
    for (String txid : blockDto.txids()) {
      if (!isValidHex(txid)) {
        return -2;
      }
    }

    // block does not meet mining target
    if (!blockDto.T().equals("0000abc000000000000000000000000000000000000000000000000000000000")) {
      return -2;
    }
    try {
      BigInteger hashValue = new BigInteger(hash, 16);
      BigInteger tValue = new BigInteger(blockDto.T(), 16);
      // hashValue < tValue
      if (hashValue.compareTo(tValue) >= 0) {
        return -3;
      }

    } catch (NumberFormatException e) {
      // strings are not valid hexadecimal values
      return -2;
    }

    // check the validity of txids
    Set<String> missing = ConcurrentHashMap.newKeySet();
    for (String txid : blockDto.txids()) {
      if (!knownObjectsMap.containsKey(txid)) {
        missing.add(txid);
      }
    }

    Set<String> missingBlock = ConcurrentHashMap.newKeySet();
    BlockEntry prevBlockEntry = null;
    String prevId = blockDto.previd();
    CompletableFuture<Integer> valueCodeFromParentId = null;

    if (prevId == null) {
      String officialGenesisHash = "00002fa163c7dab0991544424b9fd302bb1782b185e5a3bbdf12afb758e57dee";
      // genesis block checks
      if (!hash.equals(officialGenesisHash)) {
        return -1;
      }
    } else if (isValidHex(prevId)) {
      prevBlockEntry = knownBlocksEntryMap.get(prevId);
      if (prevBlockEntry == null) {
        missingBlock.add(prevId);
        valueCodeFromParentId = sendRequestsUnderTimeout(missingBlock, activeConnectionsWriters, knownBlocksEntryMap,null, invalidIds, notYetVerifiedIds)
            .thenApply(returnedBoolean -> {
              if (!returnedBoolean) {
                if(missingBlock.stream().anyMatch(invalidIds::containsKey)) {
                  return -9;
                }
                return -5;
              }

              return ancestorBlockChecks(knownBlocksEntryMap, blockDto, prevId);
            });
      } else {
        int code = ancestorBlockChecks(knownBlocksEntryMap, blockDto, prevId);
        if (code != 0) {
          return code;
        }
      }
    } else {
      return -2;
    }

    CompletableFuture<Boolean> resultAfterRequestingTxids = sendRequestsUnderTimeout(missing, activeConnectionsWriters, null, knownObjectsMap, invalidIds, notYetVerifiedIds);
    if (resultAfterRequestingTxids.join() != true) {
      if(missing.stream().anyMatch(invalidIds::containsKey)) {
        return -9;
      }
      return -5;
    }

    if (prevBlockEntry == null) {
        Integer resolvedValueCodeFromParentId = valueCodeFromParentId.join();
        if (resolvedValueCodeFromParentId != null) {
          if (resolvedValueCodeFromParentId != 0) {
            return resolvedValueCodeFromParentId;
          }
          prevBlockEntry = knownBlocksEntryMap.get(prevId);
        }
    }

    if (prevBlockEntry != null) {
      if (blockDto.txids().length > 0) {
        TransactionDto dto = knownObjectsMap.get(blockDto.txids()[0]);
        if (dto instanceof CoinbaseTransactionFields coinbase) {
          if (coinbase.height() != prevBlockEntry.height() + 1) {
            return -6;
          }
        }
      }

      UTXOExecutor.UtxoExecutionResult result = UTXOExecutor.executeBlock(blockDto, prevBlockEntry, knownObjectsMap);

      if (result.statusCode() != 0) {
        return result.statusCode();
      }

      knownBlocksEntryMap.put(hash, new BlockEntry(prevBlockEntry.height() + 1, blockDto, result.newUTXOSet()));
      return 0;
    } else {
      return -5;
    }
  }

  private static boolean isValidHex(String s) {
    if (s == null || s.length() != 64)
      return false;
    return Pattern.compile("^[0-9a-f]+$").matcher(s).matches();
  }

  private static boolean isNotAsciiPrintable(String s) {
    if (s.length() > 128)
      return true;
    for (char c : s.toCharArray()) {
      if (c < 0x20 || c > 0x7e) {
        return true;
      }
    }
    return false;
  }

  private static int ancestorBlockChecks(Map<String, BlockEntry> knownBlocksEntryMap, BlockDto blockDto, String prevId) {
    BlockEntry prevBlockEntryVariable = knownBlocksEntryMap.get(prevId);
    if (prevBlockEntryVariable == null) {
      return -5;
    }
    if (prevBlockEntryVariable.blockDto().created() >= blockDto.created()) {
      return -4;
    }
    return 0;
  }

  private static CompletableFuture<Boolean> sendRequestsUnderTimeout(Set<String> missing, Set<PrintWriter> activeConnectionsWriters,
                                                                     Map<String, BlockEntry> knownBlocksEntryMap, Map<String, TransactionDto> knownObjectsMap,
                                                                     Map<String, Integer> invalidIds, Set<String> notYetVerifiedIds) {
    return CompletableFuture.supplyAsync(() -> {
      if (missing.isEmpty()) {
        return true;
      }

      for (String id : missing) {
        var request = objectMapper.createObjectNode();
        request.put("type", "getobject");
        request.put("objectid", id);
        String jsonRequest;
        try {
          jsonRequest = objectMapper.writeValueAsString(request);
        } catch (Exception e) {
          return false;
        }
        for (PrintWriter writer : activeConnectionsWriters) {
          synchronized (writer) {
            writer.println(jsonRequest);
            writer.flush();
          }
        }
      }

      long deadline = System.currentTimeMillis() + 5000L;
      while (System.currentTimeMillis() < deadline) {
        boolean allFound = true;
        boolean isAnyInvalid = false;
        for (String id : missing) {
          if (invalidIds.containsKey(id)) {
            isAnyInvalid = true;
            break;
          }
          if ((knownBlocksEntryMap != null && !knownBlocksEntryMap.containsKey(id))
              || (knownObjectsMap != null && !knownObjectsMap.containsKey(id))
              || (notYetVerifiedIds != null && !notYetVerifiedIds.contains(id))) {
            allFound = false;
            break;
          }
        }
        if (isAnyInvalid) {
          return false;
        }
        if (allFound) {
          return true;
        }
        try {
          Thread.sleep(50);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          return false;
        }
      }
      return false;
    });
  }
}
