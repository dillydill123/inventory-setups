package inventorysetups;

import java.awt.Color;
import java.awt.Dimension;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.IntUnaryOperator;
import javax.inject.Inject;
import net.runelite.api.Client;
import net.runelite.api.Item;
import net.runelite.api.ItemComposition;
import net.runelite.api.ItemContainer;
import net.runelite.api.events.MenuOptionClicked;
import net.runelite.api.gameval.InterfaceID;
import net.runelite.api.gameval.InventoryID;
import net.runelite.api.widgets.Widget;
import net.runelite.client.callback.ClientThread;
import net.runelite.client.game.ItemManager;
import net.runelite.client.plugins.bank.BankSearch;
import net.runelite.client.plugins.banktags.BankTagsPlugin;
import net.runelite.client.plugins.banktags.BankTagsService;
import net.runelite.client.plugins.banktags.tabs.Layout;
import net.runelite.client.ui.FontManager;
import net.runelite.client.ui.overlay.Overlay;
import net.runelite.client.ui.overlay.OverlayLayer;
import net.runelite.client.ui.overlay.OverlayPosition;
import java.util.ArrayList;
import java.util.Arrays;
import net.runelite.api.EnumID;

/** A temporary bank layout cell backed by RuneLite's normal withdraw menu. */
class QuickWithdrawOverlay extends Overlay
{
	private static final int COLUMNS = BankTagsPlugin.BANK_ITEMS_PER_ROW;
	private static final int STEP_Y = BankTagsPlugin.BANK_ITEM_HEIGHT + BankTagsPlugin.BANK_ITEM_Y_PADDING;
	private static final int UNKNOWN_AMOUNT_RETRY_TICKS = 5;
	private static final Color BORDER = new Color(136, 220, 115);
	private static final Color SHORTFALL_BORDER = new Color(240, 113, 100);
	private static final Color COOLDOWN_COLOR = new Color(255, 200, 107);

	private enum Phase
	{
		GEAR, EQUIP_COOLDOWN, INVENTORY
	}

	private final Client client;
	private final ClientThread clientThread;
	private final BankSearch bankSearch;
	private final ItemManager itemManager;
	private final InventorySetupsConfig config;
	private InventorySetup setup;
	private BankTagsPlugin bankTags;
	private Layout original;
	private Layout layoutWithTile;
	private int originalOptions;
	private int quickWithdrawSlot;
	private int displayedItemId = -1;
	private int unequippedGearId = -1;
	private int itemQuantityNeeded;
	private int withdrawXLockedUntilTick;
	private boolean blockClicksUntilTileUpdates;
	private int displayedItemBankQuantity;
	private int displayedBankItemId;
	private final Set<Integer> bankItemIdsWithWithdrawAllClicks = new HashSet<>();
	private Phase withdrawalPhase = Phase.GEAR;
	private boolean hasClickedGear;
	private long equipCooldownEndsAtNanos;
	private final Map<Integer, ExpectedWithdrawal> pendingWithdrawals = new LinkedHashMap<>();
	private boolean potionDosageMismatch;

	@Inject
	QuickWithdrawOverlay(Client client, ClientThread clientThread, BankSearch bankSearch,
						 ItemManager itemManager, InventorySetupsConfig config)
	{
		this.client = client;
		this.clientThread = clientThread;
		this.bankSearch = bankSearch;
		this.itemManager = itemManager;
		this.config = config;
		setPosition(OverlayPosition.DYNAMIC);
		setLayer(OverlayLayer.ABOVE_WIDGETS);
	}

	void tick(InventorySetup selected, BankTagsPlugin tags)
	{
		if (!config.quickWithdraw())
		{
			if (setup != null)
			{
				clear();
			}
			return;
		}
		final int tick = client.getTickCount();
		if (setup != selected || bankTags != tags || !hasCurrentLayout() || (withdrawXLockedUntilTick != 0 && tick >= withdrawXLockedUntilTick))
		{
			refresh(selected, tags);
		}
	}

	void finishCooldown(InventorySetup selected, BankTagsPlugin tags)
	{
		if (withdrawalPhase == Phase.EQUIP_COOLDOWN && System.nanoTime() - equipCooldownEndsAtNanos >= 0)
		{
			resetWithdrawalState();
			refresh(selected, tags);
		}
	}

	void refresh(InventorySetup selected, BankTagsPlugin tags)
	{
		final Widget bank = client.getWidget(InterfaceID.Bankmain.ITEMS);
		if (!config.quickWithdraw() || !config.useLayouts() || selected == null || !selected.isFilterBank()
			|| tags == null || bank == null || bank.isHidden()
			|| !InventorySetupLayoutUtilities.getTagNameForLayout(selected.getName()).equals(tags.getActiveTag())
			|| tags.getActiveLayout() == null)
		{
			clear();
			return;
		}
		if (setup != selected || bankTags != tags)
		{
			clear();
		}
		if (!hasCurrentLayout())
		{
			layoutWithTile = null;
			setup = selected;
			bankTags = tags;
			original = tags.getActiveLayout();
			originalOptions = tags.getOptions();
			quickWithdrawSlot = findFreeSlot(original, (bank.getHeight() + BankTagsPlugin.BANK_ITEM_Y_PADDING) / STEP_Y);
		}

		final int previousItemId = displayedItemId;
		final int previousItemQuantityNeeded = itemQuantityNeeded;
		findNextItem();
		if (displayedItemId != previousItemId || itemQuantityNeeded < previousItemQuantityNeeded || client.getTickCount() >= withdrawXLockedUntilTick)
		{
			withdrawXLockedUntilTick = 0;
		}
		if (withdrawalPhase == Phase.EQUIP_COOLDOWN)
		{
			// Keep the existing cell in the layout so the countdown can occupy the same position.
			return;
		}
		if (displayedItemId < 0)
		{
			restoreLayout();
			return;
		}

		final int layoutItemId = potionDosageMismatch
				|| (withdrawalPhase == Phase.INVENTORY && !isGearEquipped())
				? -1 : displayedItemId;

		if (layoutWithTile == null)
		{
			layoutWithTile = new Layout(original);
			layoutWithTile.setItemAtPos(layoutItemId, quickWithdrawSlot);
			bankTags.openTag(original.getTag(), layoutWithTile,
					originalOptions & ~BankTagsService.OPTION_ALLOW_MODIFICATIONS);
			bankSearch.layoutBank();
		}
		else if (layoutWithTile.getItemAtPos(quickWithdrawSlot) != layoutItemId)
		{
			layoutWithTile.setItemAtPos(layoutItemId, quickWithdrawSlot);
			bankSearch.layoutBank();
		}
	}

	private void findNextItem()
	{
		potionDosageMismatch = false;

		final Map<Integer, Integer> inventory = counts(InventoryID.INV);
		final Map<Integer, Integer> equipment = counts(InventoryID.WORN);

		applyOptimisticWithdrawals(inventory, equipment);

		final ItemContainer bank = client.getItemContainer(InventoryID.BANK);
		displayedItemId = -1;
		itemQuantityNeeded = 0;
		if (bank == null)
		{
			return;
		}
		final Item[] bankItems = getAvailableBankItems(bank);
		if (withdrawalPhase == Phase.EQUIP_COOLDOWN)
		{
			if (System.nanoTime() - equipCooldownEndsAtNanos < 0 && !isGearEquipped())
			{
				return;
			}
			withdrawalPhase = Phase.INVENTORY;
		}
		if (withdrawalPhase == Phase.GEAR)
		{
			final NextItem nextGearItem = findNextItemToWithdraw(setup.getEquipment(), inventory, equipment, bankItems);
			if (nextGearItem != null)
			{
				setDisplayedItem(nextGearItem);
				return;
			}
			final int delay = config.quickWithdrawEquipCooldown();
			if (delay > 0 && hasClickedGear && !isGearEquipped())
			{
				withdrawalPhase = Phase.EQUIP_COOLDOWN;
				equipCooldownEndsAtNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(delay);
				return;
			}

			withdrawalPhase = Phase.INVENTORY;
		}
		else
		{
			// Reserve gear carried in the bag before looking for inventory items.
			for (InventorySetupsItem gear : setup.getEquipment())
			{
				countMissingQuantity(gear, inventory, equipment);
			}
		}
		final NextItem nextInventoryItem = findNextItemToWithdraw(setup.getInventory(), inventory, null, bankItems);
		if (nextInventoryItem != null)
		{
			setDisplayedItem(nextInventoryItem);
		}
	}

	private void setDisplayedItem(NextItem item)
	{
		displayedBankItemId = item.bankItem.getId();
		displayedItemId = itemManager.canonicalize(displayedBankItemId);
		itemQuantityNeeded = item.quantityNeeded;
		displayedItemBankQuantity = item.bankItem.getQuantity();
	}

	private boolean isGearEquipped()
	{
		final ItemContainer equipment = client.getItemContainer(InventoryID.WORN);

		return equipment != null && hasAllGearEquipped(
				setup.getEquipment(), equipment.getItems(), itemManager::canonicalize);
	}

	static boolean hasAllGearEquipped(List<InventorySetupsItem> gearToEquipList,
									  Item[] equippedGear, IntUnaryOperator canonicalize)
	{
		return findUnequippedGear(gearToEquipList, equippedGear, canonicalize) == -1;
	}

	static int findUnequippedGear(List<InventorySetupsItem> gearToEquipList, Item[] equippedGear, IntUnaryOperator canonicalize)
	{
		for (int x = 0; x < gearToEquipList.size(); x++)
		{
			final InventorySetupsItem gearToEquip = gearToEquipList.get(x);

			if (gearToEquip.getId() <= 0)
			{
				continue;
			}

			final Item item = x < equippedGear.length ? equippedGear[x] : null;

			if (item == null || item.getId() <= 0 || item.getQuantity() < Math.max(1, gearToEquip.getQuantity())
				|| !isMatchingItem(gearToEquip, canonicalize.applyAsInt(item.getId())))
			{
				return gearToEquip.getId();
			}
		}

		return -1;
	}

	private NextItem findNextItemToWithdraw(List<InventorySetupsItem> setupItems, Map<Integer, Integer> inventory,
									Map<Integer, Integer> equippedGear, Item[] bankItems)
	{
		final ItemContainer worn = client.getItemContainer(InventoryID.WORN);

		// to track unequipped gear items to display before inventory item withdrawals
		unequippedGearId = worn == null ? -1 : findUnequippedGear(
				setup.getEquipment(), worn.getItems(), itemManager::canonicalize);

		for (InventorySetupsItem setupItem : setupItems)
		{
			final int itemQuantityStillMissing = countMissingQuantity(setupItem, inventory, equippedGear);
			if (itemQuantityStillMissing == 0)
			{
				continue;
			}
			for (Item bankItem : bankItems)
			{
				if (bankItem.getId() <= 0 || bankItem.getQuantity() <= 0
					|| bankItemIdsWithWithdrawAllClicks.contains(bankItem.getId()))
				{
					continue;
				}
				final int bankItemId = itemManager.canonicalize(bankItem.getId());
				if (isMatchingItem(setupItem, bankItemId))
				{
					final ItemComposition composition = itemManager.getItemComposition(bankItem.getId());
					if (composition.getPlaceholderTemplateId() == -1)
					{
						return new NextItem(bankItem, itemQuantityStillMissing);
					}
				}
			}

			for (int bankItemId : bankItemIdsWithWithdrawAllClicks)
			{
				if (isMatchingItem(setupItem, itemManager.canonicalize(bankItemId)))
				{
					// The clicked stack is spent, but the setup still needs more of this item.
					return new NextItem(new Item(bankItemId, 0), itemQuantityStillMissing);
				}
			}

			for (Item bankItem : bankItems)
			{
				if (bankItem.getId() > 0
						&& bankItem.getQuantity() > 0
						&& !bankItemIdsWithWithdrawAllClicks.contains(bankItem.getId())
						&& isDifferentPotionDosage(setupItem.getId(), bankItem.getId()))
				{
					potionDosageMismatch = true;
					break;
				}
			}

			// detects shortfall even if withdraw-all previously not clicked (or bank has been closed/reopened)
			return new NextItem(new Item(setupItem.getId(), 0), itemQuantityStillMissing);
		}
		return null;
	}

	private static final class NextItem
	{
		private final Item bankItem;
		private final int quantityNeeded;

		private NextItem(Item bankItem, int quantityNeeded)
		{
			this.bankItem = bankItem;
			this.quantityNeeded = quantityNeeded;
		}
	}

	private static int countMissingQuantity(InventorySetupsItem setupItem, Map<Integer, Integer> inventory,
									 Map<Integer, Integer> equippedGear)
	{
		if (setupItem.getId() <= 0)
		{
			return 0;
		}
		int remainingNeededItemQuantity = Math.max(1, setupItem.getQuantity());
		if (equippedGear != null)
		{
			remainingNeededItemQuantity = subtractHeldQuantityFromNeeded(equippedGear, setupItem, remainingNeededItemQuantity);
		}
		return subtractHeldQuantityFromNeeded(inventory, setupItem, remainingNeededItemQuantity);
	}

	private void applyOptimisticWithdrawals(Map<Integer, Integer> inventory, Map<Integer, Integer> equipment)
	{
		pendingWithdrawals.entrySet().removeIf(entry ->
		{
			final int id = entry.getKey();
			final ExpectedWithdrawal withdrawal = entry.getValue();
			final int observed = inventory.getOrDefault(id, 0) + equipment.getOrDefault(id, 0);
			withdrawal.confirm(observed);
			if (withdrawal.quantity == 0)
			{
				return true;
			}
			inventory.merge(id, withdrawal.quantity, Integer::sum);
			return false;
		});
	}

	static final class ExpectedWithdrawal
	{
		private int observed;
		int quantity;

		ExpectedWithdrawal(int observed, int quantity)
		{
			this.observed = observed;
			this.quantity = quantity;
		}

		void confirm(int held)
		{
			quantity = Math.max(0, quantity - Math.max(0, held - observed));
			observed = held;
		}
	}

	private Map<Integer, Integer> counts(int containerId)
	{
		final Map<Integer, Integer> result = new LinkedHashMap<>();
		final ItemContainer container = client.getItemContainer(containerId);
		if (container != null)
		{
			for (Item item : container.getItems())
			{
				if (item.getId() > 0 && item.getQuantity() > 0)
				{
					result.merge(itemManager.canonicalize(item.getId()), item.getQuantity(), Integer::sum);
				}
			}
		}
		return result;
	}

	private static int subtractHeldQuantityFromNeeded(Map<Integer, Integer> heldQuantities, InventorySetupsItem setupItem, int itemQuantityNeeded)
	{
		for (Map.Entry<Integer, Integer> heldItem : heldQuantities.entrySet())
		{
			if (itemQuantityNeeded == 0)
			{
				break;
			}
			if (isMatchingItem(setupItem, heldItem.getKey()))
			{
				final int quantityReserved = Math.min(itemQuantityNeeded, heldItem.getValue());
				itemQuantityNeeded -= quantityReserved;
				heldItem.setValue(heldItem.getValue() - quantityReserved);
			}
		}
		return itemQuantityNeeded;
	}

	private static boolean isMatchingItem(InventorySetupsItem setupItem, int id)
	{
		return setupItem.getId() == id || setupItem.isFuzzy()
			&& InventorySetupsVariationMapping.map(setupItem.getId()) == InventorySetupsVariationMapping.map(id);
	}

	void onWithdraw(MenuOptionClicked event)
	{
		if (!isActive() || event.isConsumed() || !event.getMenuOption().startsWith("Withdraw-"))
		{
			return;
		}
		final Widget widget = event.getWidget();
		final Rectangle bounds = tileBounds();
		if (widget == null || bounds == null || (event.getParam1() != InterfaceID.Bankmain.ITEMS
			&& event.getParam1() != InterfaceID.Bankmain.BANKTAGS_DISPLAY_ITEMS)
			|| !bounds.contains(widget.getBounds().getCenterX(), widget.getBounds().getCenterY()))
		{
			return;
		}
		if (withdrawalPhase == Phase.EQUIP_COOLDOWN || blockClicksUntilTileUpdates || withdrawXLockedUntilTick != 0
			|| displayedItemBankQuantity == 0 || widget.getItemId() <= 0 || itemManager.canonicalize(widget.getItemId()) != displayedItemId)
		{
			event.consume();
			return;
		}
		if (withdrawalPhase == Phase.INVENTORY && !isGearEquipped())
		{
			event.consume();
			return;
		}
		if (withdrawalPhase == Phase.GEAR)
		{
			hasClickedGear = true;
		}
		final int quantity = Math.min(withdrawQuantity(event.getMenuOption()), displayedItemBankQuantity);
		if (quantity <= 0)
		{
			withdrawXLockedUntilTick = client.getTickCount() + UNKNOWN_AMOUNT_RETRY_TICKS;
			return;
		}
		if ("Withdraw-All".equals(event.getMenuOption()))
		{
			// The bank can report the old stack until the withdrawal arrives.
			bankItemIdsWithWithdrawAllClicks.add(displayedBankItemId);
		}
		blockClicksUntilTileUpdates = true;
		final int id = displayedItemId;
		final int observed = counts(InventoryID.INV).getOrDefault(id, 0)
			+ counts(InventoryID.WORN).getOrDefault(id, 0);
		final ExpectedWithdrawal previous = pendingWithdrawals.get(id);
		if (previous != null)
		{
			previous.confirm(observed);
		}
		pendingWithdrawals.put(id, new ExpectedWithdrawal(
				observed,
				quantity + (previous == null ? 0 : previous.quantity)
		));
		// Let the bank handle the click before we replace the item in the tile.
		final InventorySetup clickedSetup = setup;
		final BankTagsPlugin clickedBank = bankTags;
		clientThread.invokeLater(() ->
		{
			if (setup == clickedSetup && bankTags == clickedBank)
			{
				if (isActive())
				{
					refresh(clickedSetup, clickedBank);
				}
				// Consecutive copies can occupy the same tile with the same ID and quantity.
				// A completed optimistic refresh still makes the next click valid.
				blockClicksUntilTileUpdates = false;
			}
		});
	}

	private int withdrawQuantity(String option)
	{
		if ("Withdraw-All".equals(option))
		{
			return displayedItemBankQuantity;
		}
		try
		{
			return Integer.parseInt(option.substring("Withdraw-".length()));
		}
		catch (NumberFormatException e)
		{
			return 0;
		}
	}

	private boolean isActive()
	{
		return layoutWithTile != null && bankTags.getActiveLayout() == layoutWithTile;
	}

	private boolean hasCurrentLayout()
	{
		return bankTags != null && (isActive() || (layoutWithTile == null && bankTags.getActiveLayout() == original));
	}

	private void restoreLayout()
	{
		if (isActive())
		{
			bankTags.openTag(original.getTag(), original, originalOptions);
			final Widget bank = client.getWidget(InterfaceID.Bankmain.ITEMS);
			if (bank != null && !bank.isHidden())
			{
				bankSearch.layoutBank();
			}
		}
		layoutWithTile = null;
	}

	void clear()
	{
		restoreLayout();
		original = null;
		setup = null;
		bankTags = null;
		displayedItemId = -1;
		unequippedGearId = -1;
		itemQuantityNeeded = 0;
		displayedItemBankQuantity = 0;
		bankItemIdsWithWithdrawAllClicks.clear();
		withdrawXLockedUntilTick = 0;
		blockClicksUntilTileUpdates = false;
		pendingWithdrawals.clear();
		withdrawalPhase = Phase.GEAR;
		hasClickedGear = false;
		equipCooldownEndsAtNanos = 0;
		potionDosageMismatch = false;
	}

	static int findFreeSlot(Layout layout, int visibleRows)
	{
		for (int index = visibleRows * COLUMNS - 1; index >= 0; index--)
		{
			if (layout.getItemAtPos(index) < 0)
			{
				return index;
			}
		}
		int last = layout.size() - 1;
		while (last >= 0 && layout.getItemAtPos(last) < 0)
		{
			last--;
		}
		return (last / COLUMNS + 2) * COLUMNS - 1;
	}

	private Rectangle tileBounds()
	{
		final Widget bank = client.getWidget(InterfaceID.Bankmain.ITEMS);
		if (bank == null || bank.isHidden())
		{
			return null;
		}
		final Rectangle area = bank.getBounds();
		final int x = area.x + BankTagsPlugin.BANK_ITEM_START_X
			+ quickWithdrawSlot % COLUMNS * (BankTagsPlugin.BANK_ITEM_WIDTH + BankTagsPlugin.BANK_ITEM_X_PADDING);
		final int y = area.y + BankTagsPlugin.BANK_ITEM_START_Y + quickWithdrawSlot / COLUMNS * STEP_Y - bank.getScrollY();
		final Rectangle cell = new Rectangle(x, y, BankTagsPlugin.BANK_ITEM_WIDTH, BankTagsPlugin.BANK_ITEM_HEIGHT);
		return area.contains(cell) ? cell : null;
	}

	static long cooldownSecondsRemaining(long deadline, long now)
	{
		final long nanosRemaining = Math.max(0, deadline - now);
		return (nanosRemaining + TimeUnit.SECONDS.toNanos(1) - 1) / TimeUnit.SECONDS.toNanos(1);
	}

	private void drawCooldown(Graphics2D graphics, Rectangle cell)
	{
		graphics.setColor(new Color(45, 37, 28));
		graphics.fillRect(cell.x, cell.y, cell.width, cell.height);
		graphics.setColor(COOLDOWN_COLOR);
		graphics.drawRect(cell.x, cell.y, cell.width - 1, cell.height - 1);
		graphics.setFont(FontManager.getRunescapeSmallFont());
		drawShadowedString(graphics, "Equip Gear!", cell.x + 5, cell.y + 12);
		drawShadowedString(graphics,
				cooldownSecondsRemaining(equipCooldownEndsAtNanos, System.nanoTime()) + "s",
				cell.x + 11, cell.y + 25);
	}

	private void drawShadowedString(Graphics2D graphics, String text, int x, int y)
	{
		final Color foreground = graphics.getColor();

		graphics.setColor(Color.BLACK);

		for (int dx = -1; dx <= 1; dx++)
		{
			for (int dy = -1; dy <= 1; dy++)
			{
				graphics.drawString(text, x + dx, y + dy);
			}
		}

		graphics.setColor(foreground);
		graphics.drawString(text, x, y);
	}

	private Item[] getAvailableBankItems(ItemContainer bank)
	{
		final List<Item> items = new ArrayList<>(Arrays.asList(bank.getItems()));
		final Widget container = client.getWidget(InterfaceID.Bankmain.ITEMS);

		if (container == null || container.getChildren() == null)
		{
			return bank.getItems();
		}

		final Set<Integer> addedIds = new HashSet<>();

		for (Widget widget : container.getChildren())
		{
			if (widget == null || widget.isHidden())
			{
				continue;
			}

			final int id = widget.getItemId();
			final int quantity = widget.getItemQuantity();

			if (id <= 0 || quantity <= 0 || quantity == Integer.MAX_VALUE
					|| bank.count(id) > 0)
			{
				continue;
			}

			if (addedIds.add(id))
			{
				items.add(new Item(id, quantity));
			}
		}

		return items.toArray(new Item[0]);
	}

	private boolean isDifferentPotionDosage(int requiredId, int availableId)
	{
		if (requiredId == availableId || availableId == 229)
		{
			return false;
		}

		for (int enumId : client.getEnum(EnumID.POTIONSTORE_POTIONS).getIntVals())
		{
			final int[] variants = client.getEnum(enumId).getIntVals();

			boolean requiredFound = false;
			boolean availableFound = false;

			for (int id : variants)
			{
				requiredFound |= id == requiredId;
				availableFound |= id == availableId;
			}

			if (requiredFound && availableFound)
			{
				return true;
			}
		}

		return false;
	}

	@Override
	public Dimension render(Graphics2D graphics)
	{
		final Rectangle cell = isActive() || (withdrawalPhase == Phase.EQUIP_COOLDOWN && hasCurrentLayout())
			? tileBounds() : null;

		if (cell == null)
		{
			return null;
		}

		if ( withdrawalPhase == Phase.EQUIP_COOLDOWN) {
			drawCooldown(graphics, cell);
		}
		else if ( displayedItemId > 0)
		{
			final boolean shortfall = displayedItemBankQuantity == 0;
			final boolean blocked = withdrawalPhase == Phase.INVENTORY && !isGearEquipped();

			if (shortfall || blocked)
			{
				final int imageId = blocked && unequippedGearId > 0
						? unequippedGearId : displayedItemId;

				graphics.setColor(new Color(45, 37, 28));
				graphics.fillRect(cell.x, cell.y, cell.width, cell.height);
				graphics.drawImage(itemManager.getImage(imageId), cell.x, cell.y, null);
			}

			graphics.setColor(shortfall || blocked ? SHORTFALL_BORDER : BORDER);
			graphics.drawRect(cell.x, cell.y, cell.width - 1, cell.height - 1);
			graphics.setFont(FontManager.getRunescapeSmallFont());

			if (!blocked)
			{
				drawShadowedString(graphics, Integer.toString(itemQuantityNeeded),
						cell.x + 2, cell.y + cell.height - 3);
			}

			if (blocked || shortfall)
			{
				final String warning = blocked ? "Equip Gear First!"
						: potionDosageMismatch ? "Change Potion Dosage!"
						: "Insufficient Stock!";
				final int textWidth = graphics.getFontMetrics().stringWidth(warning);

				drawShadowedString(graphics, warning,
						cell.x + (cell.width - textWidth) / 2,
						cell.y + cell.height + 8);
			}
		}

		return null;
	}

	void resetWithdrawalState( )
	{
		pendingWithdrawals.clear();
		bankItemIdsWithWithdrawAllClicks.clear();
		withdrawalPhase = Phase.GEAR;
		hasClickedGear = false;
		equipCooldownEndsAtNanos = 0;
		withdrawXLockedUntilTick = 0;
		blockClicksUntilTileUpdates = false;
	}


	public void onMenuOptionClicked(MenuOptionClicked event)
	{

		if(event.getParam1() ==  InterfaceID.Bankmain.DEPOSITINV) {
			resetWithdrawalState();
			return;
		}

		if(event.getParam1() == InterfaceID.Bankmain.DEPOSITWORN){
			resetWithdrawalState();
			return;
		}

		if(event.getMenuOption().startsWith("Deposit-")){
			resetWithdrawalState();
		}
	}
}
