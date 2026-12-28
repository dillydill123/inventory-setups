package inventorysetups;

import net.runelite.client.game.ItemManager;
import net.runelite.client.plugins.banktags.tabs.Layout;
import net.runelite.client.plugins.banktags.tabs.LayoutManager;
import org.junit.Before;
import org.junit.Test;

import java.util.Collections;

import static org.junit.Assert.assertArrayEquals;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class InventorySetupLayoutUtilitiesTest
{
	private static final int OLD = 100;
	private static final int NEW = 200;
	private static final int OTHER = 300;
	private static final int OLD_PLACEHOLDER = 101;

	private final ItemManager itemManager = mock(ItemManager.class);
	private final LayoutManager layoutManager = mock(LayoutManager.class);
	private final InventorySetup setup = mock(InventorySetup.class);
	private InventorySetupLayoutUtilities utilities;

	@Before
	public void setUp()
	{
		when(itemManager.canonicalize(anyInt())).thenAnswer(i -> i.getArgument(0));
		when(itemManager.canonicalize(OLD_PLACEHOLDER)).thenReturn(OLD);
		when(setup.getName()).thenReturn("Vorkath");
		utilities = new InventorySetupLayoutUtilities(itemManager, null, layoutManager, null, null);
	}

	private Layout givenLayout(int... ids)
	{
		Layout layout = new Layout("tag", ids);
		when(layoutManager.loadLayout(anyString())).thenReturn(layout);
		return layout;
	}

	@Test
	public void keepsPosition()
	{
		Layout layout = givenLayout(-1, OTHER, -1, OLD);
		utilities.replaceInLayout(setup, OLD, NEW);
		assertArrayEquals(new int[]{-1, OTHER, -1, NEW}, layout.getLayout());
		verify(layoutManager).saveLayout(layout);
	}

	@Test
	public void replacesEveryCopyIncludingPlaceholders()
	{
		Layout layout = givenLayout(OLD, OTHER, OLD_PLACEHOLDER);
		utilities.replaceInLayout(setup, OLD, NEW);
		assertArrayEquals(new int[]{NEW, OTHER, NEW}, layout.getLayout());
	}

	@Test
	public void leavesLayoutWhenOldItemStillUsed()
	{
		Layout layout = givenLayout(OLD, OTHER);
		when(setup.getInventory()).thenReturn(Collections.singletonList(
			new InventorySetupsItem(OLD, "old", 1, false, InventorySetupsStackCompareID.None)));
		utilities.replaceInLayout(setup, OLD, NEW);
		assertArrayEquals(new int[]{OLD, OTHER}, layout.getLayout());
		verify(layoutManager, never()).saveLayout(layout);
	}

	@Test
	public void leavesLayoutWhenNewItemAlreadyPlaced()
	{
		Layout layout = givenLayout(OLD, NEW);
		utilities.replaceInLayout(setup, OLD, NEW);
		assertArrayEquals(new int[]{OLD, NEW}, layout.getLayout());
		verify(layoutManager, never()).saveLayout(layout);
	}

	@Test
	public void doesNothingWithoutLayout()
	{
		utilities.replaceInLayout(setup, OLD, NEW);
		verify(layoutManager, never()).saveLayout(org.mockito.ArgumentMatchers.any());
	}
}
