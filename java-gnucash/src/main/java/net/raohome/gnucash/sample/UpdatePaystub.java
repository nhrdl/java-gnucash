/********************************************************************\
 * This program is free software; you can redistribute it and/or    *
 * modify it under the terms of the GNU General Public License as   *
 * published by the Free Software Foundation; either version 2 of   *
 * the License, or (at your option) any later version.              *
 *                                                                  *
 * This program is distributed in the hope that it will be useful,  *
 * but WITHOUT ANY WARRANTY; without even the implied warranty of   *
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the    *
 * GNU General Public License for more details.                     *
 *                                                                  *
 * You should have received a copy of the GNU General Public License*
 * along with this program; if not, contact:                        *
 *                                                                  *
 * Free Software Foundation           Voice:  +1-617-542-5942       *
 * 51 Franklin Street, Fifth Floor    Fax:    +1-617-542-2652       *
 * Boston, MA  02110-1301,  USA       gnu@gnu.org                   *
 *                                                                  *
\********************************************************************/
package net.raohome.gnucash.sample;

import java.math.BigDecimal;
import java.nio.file.Paths;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

import com.fasterxml.jackson.core.type.TypeReference;

import net.raohome.Paystub;
import net.raohome.Paystub.LineItem;
import net.raohome.Paystub.PaystubInformation;
import net.raohome.gnucash.objects.Account;
import net.raohome.gnucash.objects.Commodity;
import net.raohome.gnucash.objects.Engine;
import net.raohome.gnucash.objects.GList;
import net.raohome.gnucash.objects.JSONUtils;
import net.raohome.gnucash.objects.Session;
import net.raohome.gnucash.objects.Split;
import net.raohome.gnucash.objects.Session.SessionMode;
import net.raohome.gnucash.objects.Transaction;

import static net.raohome.gnucash.sample.UpdateMortgateRecord.findAccountForGUID;

public class UpdatePaystub {
	/**
	 * Max days between paystub pay date and bank deposit date to consider a match.
	 */
	private static final int MATCH_WINDOW_DAYS = 7;

	public static void main(String[] args) {
		if (args.length != 4) {
			System.err.println(
					"Usage UpdatePaystub <gnucash file path> <paystub splits defintion path> <pdf file path> <bank deposit description>");
			System.exit(1);
		}
		Engine.init();
		try (Session session = Session.newSession()) {
			session.beginSession(args[0], SessionMode.SESSION_NORMAL_OPEN);
			session.load();

			TypeReference<Map<String, String>> splitAccountsTableRef = new TypeReference<Map<String, String>>() {
			};

			Map<String, String> splitAccountsTable = JSONUtils.fromJson(Paths.get(args[1]), splitAccountsTableRef);

			GList<Account> list = session.getBook().getRootAccount().getDescendends();

			List<Account> javaList = list.toJavaList(Account::new);

			Collection<PaystubInformation> paystubInformationList = Paystub.getPaystubInformation(args[2]);
			TransactionHandler handler = new TransactionHandler();

			handler.javaList = javaList;
			handler.splitAccountsTable = splitAccountsTable;
			handler.session = session;
			handler.depositDescription = args[3];

			String comment = String.format("Imported from %s", args[2]);

			for (PaystubInformation psi : paystubInformationList) {

				boolean canProceed = true;
				for (LineItem item : psi.deductions) {
					if ("RSU".equals(item.key())) {
						canProceed = false;
						break;
					}
				}
				if (!canProceed) {
					System.out.printf("Seems like RSU transaction on - %s. Skipping...%n", psi.payDate);
					continue;
				}
				System.out.printf("%s%n", psi);

				Transaction trans = findDownloadedTransaction(handler, psi);
				boolean existing = trans != null;
				if (existing) {
					System.out.printf("Updating downloaded transaction dated %s%n", trans.getDate());
					trans.beginEdit();
					// Drop the placeholder (Imbalance/Orphan) splits; the bank split stays
					for (Split split : new ArrayList<>(trans.getSplitList().toJavaList(Split::new))) {
						if (isPlaceholderAccount(split.getAccount())) {
							System.out.println("Destroying:" + split.getAccount().getName());
							split.destroy();
						}

					}

					String description = trans.getDescription();
					if (description == null) {
						trans.setDescription(comment);
					} else {
						String cmt = String.format("%s: %s", description, comment);
						trans.setDescription(cmt);
					}
				} else {
					trans = createTransaction(session, comment, psi.payDate);
				}
				handler.transaction = trans;

				handler.addNegativeSplit("Gross", psi.gross);
				if (!existing) {
					handler.addSplit("Net Pay", psi.netPay);
				}
				ArrayList<Split> splitList = new ArrayList<>(trans.getSplitList().toJavaList(Split::new));
				List<LineItem> nonExisting = psi.deductions.stream().filter(l -> {
					return splitExists(l, splitList, handler);
				}).toList();

				for (LineItem lineItem : nonExisting) {
					handler.addSplit(lineItem.key(), lineItem.amount());
				}

				nonExisting = psi.taxes.stream().filter(l -> {
					return splitExists(l, splitList, handler);
				}).toList();
				for (LineItem lineItem : nonExisting) {
					handler.addSplit(lineItem.key(), lineItem.amount());
				}

				trans.commitEdit();
			}

			session.save();
		}
	}

	private static boolean splitExists(LineItem item, List<Split> splitList, TransactionHandler handler) {
		if ("Miscellaneous".equals(item.key()) && BigDecimal.ZERO.compareTo(item.amount()) > 0) {
			return false;
		}
		String guid = handler.splitAccountsTable.get(item.key());
		if (guid == null) {
			System.err.printf("Cannot find account for %s%n", item.key());
			throw new RuntimeException(String.format("Cannot find account for %s", item.key()));
		}
		Optional<Account> account = findAccountForGUID(handler.javaList, guid);
		for (Split split : splitList) {
			String acctName = split.getAccount().getName();
			if (account.get().getName().equals(acctName)) {
				return false;
			}
		}
		return true;
	}

	private static boolean isPlaceholderAccount(Account account) {
		String name = account.getName();
		return name.startsWith("Imbalance") || name.startsWith("Orphan") || name.startsWith("Finovera");
	}

	/**
	 * Looks in the Net Pay account for a transaction (typically downloaded from the
	 * financial institution) whose description contains the deposit description
	 * supplied on the command line and whose Net Pay split has the same amount,
	 * dated within {@link #MATCH_WINDOW_DAYS} of the pay date. The closest date
	 * wins. Returns null when there is no match.
	 */
	private static Transaction findDownloadedTransaction(TransactionHandler handler, PaystubInformation psi) {
		String netPayGuid = handler.splitAccountsTable.get("Net Pay");
		if (netPayGuid == null) {
			return null;
		}
		Account netPayAccount = findAccountForGUID(handler.javaList, netPayGuid).orElseThrow();

		List<Transaction> candidates = new ArrayList<>();
		for (Transaction trans : netPayAccount.getTransactions()) {
			long days = Math.abs(ChronoUnit.DAYS.between(trans.getDate(), psi.payDate));
			if (days <= MATCH_WINDOW_DAYS && matches(trans, netPayGuid, psi.netPay, handler.depositDescription)) {
				candidates.add(trans);
			}
		}

		return candidates.stream()
				.min((a, b) -> Long.compare(Math.abs(ChronoUnit.DAYS.between(a.getDate(), psi.payDate)),
						Math.abs(ChronoUnit.DAYS.between(b.getDate(), psi.payDate))))
				.orElse(null);
	}

	private static boolean matches(Transaction trans, String netPayGuid, BigDecimal netPay, String depositDescription) {
		String description = trans.getDescription();
		if (description == null || !description.toUpperCase().contains(depositDescription.toUpperCase())) {
			return false;
		}
		for (Split split : trans.getSplitList().toJavaList(Split::new)) {
			if (netPayGuid.equals(split.getAccount().getGUID().guidToString())
					&& split.getAmount().compareTo(netPay) == 0) {
				return true;
			}
		}
		return false;
	}

	private static Transaction createTransaction(Session session, String comment, LocalDate date) {
		Commodity usd = session.getBook().getCommidityTable().lookup("CURRENCY", "USD");

		Transaction trans = Transaction.newTransaction(session.getBook());
		trans.beginEdit();

		trans.setCurrency(usd);
		trans.setDescription(comment);
		trans.setDate(date);
		return trans;
	}

	static class TransactionHandler {
		public Transaction transaction;
		List<Account> javaList;
		Map<String, String> splitAccountsTable;
		Session session;
		/**
		 * Text identifying the bank deposit; matched case-insensitively against the
		 * description.
		 */
		String depositDescription;

		public Split addNegativeSplit(String keyword, BigDecimal amount) {
			return addSplit(keyword, amount.negate());
		}

		public Split createSplit(String keyword) {
			String guid = splitAccountsTable.get(keyword);
			if (guid == null) {
				System.err.printf("Cannot find account for %s%n", keyword);
				return null;
			}
			Optional<Account> account = findAccountForGUID(javaList, guid);
			Split split = Split.newSplit(session.getBook());
			split.setAccount(account.orElseThrow());
			split.setParent(transaction);

			return split;
		}

		public Split addShareSplit(String keyword, BigDecimal value, BigDecimal quantity) {
			String guid = splitAccountsTable.get(keyword);
			if (guid == null) {
				System.err.printf("Cannot find account for %s%n", keyword);
				return null;
			}
			Optional<Account> account = findAccountForGUID(javaList, guid);
			Split split = Split.newSplit(session.getBook());
			split.setAccount(account.orElseThrow());
			split.setParent(transaction);

			split.setValue(value);
			split.setAmount(quantity);

			return split;
		}

		public Split addSplit(String keyword, BigDecimal amount) {
			String guid = splitAccountsTable.get(keyword);
			if (guid == null) {
				System.err.printf("Cannot find account for %s%n", keyword);
				return null;
			}
			Optional<Account> account = findAccountForGUID(javaList, guid);
			Split split = Split.newSplit(session.getBook());
			split.setValue(amount);
			split.setAccount(account.orElseThrow());
			split.setAmount(amount);
			split.setMemo(keyword);
			split.setParent(transaction);
			return split;
		}
	}
}
