package inventorysetups;

import java.util.List;
import net.runelite.api.Item;
import net.runelite.client.plugins.banktags.tabs.Layout;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class QuickWithdrawOverlayTest
{
	@Test
	public void equipCheckRequiresGearInTheCorrectSlotsAndEnoughAmmo()
	{
		final List<InventorySetupsItem> required = List.of(
			new InventorySetupsItem(100, "Helmet", 1, false, InventorySetupsStackCompareID.None),
			InventorySetupsItem.getDummyItem(),
			new InventorySetupsItem(200, "Ammo", 30, false, InventorySetupsStackCompareID.None));
		assertFalse(QuickWithdrawOverlay.hasAllGearEquipped(required,
			new Item[]{new Item(100, 1), null, new Item(200, 29)}, id -> id));
		assertFalse(QuickWithdrawOverlay.hasAllGearEquipped(required,
			new Item[]{null, new Item(100, 1), new Item(200, 30)}, id -> id));
		assertTrue(QuickWithdrawOverlay.hasAllGearEquipped(required,
			new Item[]{new Item(101, 1), null, new Item(200, 31)}, id -> id == 101 ? 100 : id));
	}

	@Test
	public void equipCountdownRoundsUpUntilTheCooldownEnds()
	{
		final long deadline = 3_000_000_000L;
		assertEquals(3, QuickWithdrawOverlay.cooldownSecondsRemaining(deadline, 0L));
		assertEquals(1, QuickWithdrawOverlay.cooldownSecondsRemaining(deadline, deadline - 1));
		assertEquals(0, QuickWithdrawOverlay.cooldownSecondsRemaining(deadline, deadline));
	}

	@Test
	public void keepsTheSetupCellsIntact()
	{
		final Layout layout = new Layout("test");
		layout.setItemAtPos(101, 31);
		assertEquals(30, QuickWithdrawOverlay.findFreeSlot(layout, 4));
		assertEquals(101, layout.getItemAtPos(31));
	}

	@Test
	public void appendsWhenTheVisibleLayoutIsFull()
	{
		final Layout layout = new Layout("test");
		for (int i = 0; i < 8; i++)
		{
			layout.setItemAtPos(100 + i, i);
		}
		assertEquals(15, QuickWithdrawOverlay.findFreeSlot(layout, 1));
	}

	@Test
	public void onlyUnconfirmedQuantityRemainsPredicted()
	{
		final QuickWithdrawOverlay.ExpectedWithdrawal withdrawal =
			new QuickWithdrawOverlay.ExpectedWithdrawal(20, 10);
		withdrawal.confirm(24);
		assertEquals(6, withdrawal.quantity);
		withdrawal.confirm(24);
		assertEquals(6, withdrawal.quantity);
		withdrawal.confirm(30);
		assertEquals(0, withdrawal.quantity);
	}
}
